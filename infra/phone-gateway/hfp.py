"""Bluetooth hands-free (HFP 1.7, hands-free role) for one phone: dial, hang up, call state and
the call's audio, the way a car kit does it. BlueZ hands over the RFCOMM link through its Profile
API; the call audio is a CVSD SCO link carrying 8 kHz 16-bit PCM."""

import asyncio
import logging
import os
import re
import socket
import threading
from typing import Callable

from dbus_next import Variant
from dbus_next.aio import MessageBus
from dbus_next.service import ServiceInterface, method

log = logging.getLogger("hfp")

HFP_HF_UUID = "0000111e-0000-1000-8000-00805f9b34fb"
HFP_AG_UUID = "0000111f-0000-1000-8000-00805f9b34fb"
PROFILE_PATH = "/com/rakazo/phone_gateway/hfp"

# AT+BRSF: caller ID, remote volume and enhanced call status. No codec negotiation, so the
# phone uses CVSD, which every controller carries over HCI.
HF_FEATURES = (1 << 2) | (1 << 4) | (1 << 5)
# The SDP record's own bitmap: caller ID and remote volume.
SDP_FEATURES = (1 << 2) | (1 << 4)

SAMPLE_RATE = 8000


def phone_number(text: str) -> str:
    """Digits a phone dials, keeping a leading +. Raises ValueError when none are left."""
    text = text.strip()
    digits = re.sub(r"\D", "", text)
    if not digits:
        raise ValueError(f"Not a phone number: {text!r}")
    return ("+" if text.startswith("+") else "") + digits


def parse_line(line: str) -> tuple[str, list[str]]:
    """'+CIEV: 2,1' -> ('+CIEV', ['2', '1']); 'OK' -> ('OK', [])."""
    head, sep, rest = line.partition(":")
    if not sep:
        return line.strip(), []
    return head.strip(), [part.strip().strip('"') for part in rest.split(",")] if rest.strip() else []


def indicator_names(line: str) -> list[str]:
    """Names from '+CIND: ("service",(0,1)),("call",(0,1)),...', in the phone's order."""
    return re.findall(r'\(\s*"([^"]+)"', line)


class CallState:
    """Follows the call and callsetup indicators of one call."""

    def __init__(self) -> None:
        self.call = 0
        self.setup = 0
        self.answered = False
        self.ended = asyncio.Event()

    def update(self, name: str, value: int) -> None:
        if name == "call":
            self.call = value
            if value:
                self.answered = True
            elif self.answered:
                self.ended.set()
        elif name in ("callsetup", "call_setup"):
            previous, self.setup = self.setup, value
            # Setup ending with no call means busy, rejected or unanswered.
            if previous and not value and not self.call:
                self.ended.set()


class _Profile(ServiceInterface):
    def __init__(self, gateway: "HandsFree") -> None:
        super().__init__("org.bluez.Profile1")
        self.gateway = gateway

    @method()
    def Release(self) -> None:  # noqa: N802 (D-Bus names)
        pass

    @method()
    def NewConnection(self, device: "o", fd: "h", properties: "a{sv}") -> None:  # noqa: F821,N802
        # dbus-next leaves received descriptors open, so this one is ours to close.
        self.gateway.attach(device, fd)

    @method()
    def RequestDisconnection(self, device: "o") -> None:  # noqa: F821,N802
        self.gateway.detach()


class HandsFree:
    """The service-level link to the phone and its calls. Methods run on the asyncio loop."""

    def __init__(self, phone_address: str, adapter: str = "hci0") -> None:
        self.phone_address = phone_address.upper()
        self.adapter = adapter
        self.device_path = f"/org/bluez/{adapter}/dev_" + self.phone_address.replace(":", "_")
        self.loop: asyncio.AbstractEventLoop | None = None
        self.bus: MessageBus | None = None
        self.adapter_address = ""
        self.link: socket.socket | None = None
        self.ready = asyncio.Event()
        self.indicators: list[str] = []
        self.call: CallState | None = None
        self._reader: asyncio.Task | None = None
        self._pending: asyncio.Future | None = None
        self._lines: list[str] = []
        self._lock = asyncio.Lock()

    async def start(self, bus: MessageBus) -> None:
        self.loop = asyncio.get_running_loop()
        self.bus = bus
        adapter = await self._interface(f"/org/bluez/{self.adapter}", "org.freedesktop.DBus.Properties")
        address = await adapter.call_get("org.bluez.Adapter1", "Address")
        self.adapter_address = address.value
        bus.export(PROFILE_PATH, _Profile(self))
        manager = await self._interface("/org/bluez", "org.bluez.ProfileManager1")
        await manager.call_register_profile(
            PROFILE_PATH,
            HFP_HF_UUID,
            {
                "Name": Variant("s", "Rakazo phone gateway"),
                "Version": Variant("q", 0x0107),
                "Features": Variant("q", SDP_FEATURES),
            },
        )
        asyncio.create_task(self._keep_connected())

    async def _interface(self, path: str, name: str):
        assert self.bus
        introspection = await self.bus.introspect("org.bluez", path)
        return self.bus.get_proxy_object("org.bluez", path, introspection).get_interface(name)

    async def _keep_connected(self) -> None:
        """Connects to the phone whenever the link is down, as a car kit does when it starts."""
        while True:
            if not self.ready.is_set():
                try:
                    device = await self._interface(self.device_path, "org.bluez.Device1")
                    await device.call_connect_profile(HFP_AG_UUID)
                except Exception as error:  # the phone may be away or off
                    log.info("Phone not connected yet: %s", error)
            await asyncio.sleep(15)

    # Called by BlueZ through the profile, on the loop.
    def attach(self, device: str, fd: int) -> None:
        if device != self.device_path:
            log.warning("Ignoring hands-free connection from %s", device)
            os.close(fd)
            return
        self.detach()
        link = socket.socket(fileno=fd)
        link.setblocking(False)
        self.link = link
        self._reader = asyncio.create_task(self._read())
        asyncio.create_task(self._establish())

    def detach(self) -> None:
        self.ready.clear()
        if self._reader:
            self._reader.cancel()
            self._reader = None
        if self.link:
            self.link.close()
            self.link = None
        if self.call:
            self.call.ended.set()

    async def _establish(self) -> None:
        try:
            await self.command(f"AT+BRSF={HF_FEATURES}")
            ranges = await self.command("AT+CIND=?")
            self.indicators = indicator_names(next((l for l in ranges if l.startswith("+CIND")), ""))
            await self.command("AT+CIND?")
            await self.command("AT+CMER=3,0,0,1")
            await self.command("AT+CLIP=1")
            self.ready.set()
            log.info("Hands-free link to %s is up", self.phone_address)
        except Exception:
            log.exception("Could not set up the hands-free link")
            self.detach()

    async def _read(self) -> None:
        assert self.loop and self.link
        buffer = b""
        while True:
            data = await self.loop.sock_recv(self.link, 1024)
            if not data:
                log.info("Phone closed the hands-free link")
                self.detach()
                return
            buffer += data
            *lines, buffer = re.split(rb"\r\n|\r|\n", buffer)
            for raw in lines:
                line = raw.decode(errors="replace").strip()
                if line:
                    self._received(line)

    def _received(self, line: str) -> None:
        name, values = parse_line(line)
        if name == "+CIEV" and len(values) == 2 and self.indicators:
            index = int(values[0]) - 1
            if 0 <= index < len(self.indicators) and self.call:
                self.call.update(self.indicators[index], int(values[1]))
            return
        if name in ("RING", "+CLIP", "+VGS", "+VGM", "+BSIR", "+CCWA", "+BVRA"):
            return
        if self._pending and not self._pending.done():
            if name in ("OK", "ERROR", "+CME ERROR", "NO CARRIER", "BUSY", "NO ANSWER"):
                if name == "OK":
                    self._pending.set_result(self._lines)
                else:
                    self._pending.set_exception(RuntimeError(f"Phone answered {line}"))
            else:
                self._lines.append(line)

    async def command(self, text: str, timeout: float = 10) -> list[str]:
        """Sends one AT command and returns the lines before its OK."""
        assert self.loop
        async with self._lock:
            if not self.link:
                raise RuntimeError("The phone is not connected over Bluetooth")
            self._lines = []
            self._pending = self.loop.create_future()
            await self.loop.sock_sendall(self.link, (text + "\r").encode())
            return await asyncio.wait_for(self._pending, timeout)

    async def dial(self, number: str) -> CallState:
        await asyncio.wait_for(self.ready.wait(), 20)
        self.call = CallState()
        await self.command(f"ATD{phone_number(number)};")
        return self.call

    async def hang_up(self) -> None:
        if self.link:
            try:
                await self.command("AT+CHUP")
            except Exception as error:
                log.info("Hang up: %s", error)


class Sco:
    """The call's audio. Each packet the phone sends is answered with one of the same size, so
    what is spoken keeps pace with the line. [listen] hears the phone's 8 kHz PCM and [speak]
    fills the reply."""

    def __init__(
        self,
        adapter_address: str,
        phone_address: str,
        listen: Callable[[bytes], None],
        speak: Callable[[int], bytes],
    ) -> None:
        self.adapter_address = adapter_address
        self.phone_address = phone_address
        self.listen = listen
        self.speak = speak
        self.connected = threading.Event()
        self._closed = False
        self._server = self._socket()
        self._server.bind(adapter_address.encode())
        self._server.listen(1)
        self._link: socket.socket | None = None
        threading.Thread(target=self._accept, name="sco-accept", daemon=True).start()

    @staticmethod
    def _socket() -> socket.socket:
        return socket.socket(socket.AF_BLUETOOTH, socket.SOCK_SEQPACKET, socket.BTPROTO_SCO)

    def _accept(self) -> None:
        try:
            link, _ = self._server.accept()
        except OSError:
            return
        self._run(link)

    def connect(self) -> None:
        """Opens the audio link from this side, for phones that wait for the hands-free to."""
        if self.connected.is_set() or self._closed:
            return
        link = self._socket()
        link.bind(self.adapter_address.encode())
        link.connect(self.phone_address.encode())
        threading.Thread(target=self._run, args=(link,), name="sco", daemon=True).start()

    def _run(self, link: socket.socket) -> None:
        if self.connected.is_set() or self._closed:
            link.close()
            return
        self._link = link
        self.connected.set()
        log.info("Call audio connected")
        try:
            while not self._closed:
                packet = link.recv(1024)
                if not packet:
                    break
                self.listen(packet)
                link.send(self.speak(len(packet)))
        except OSError as error:
            if not self._closed:
                log.info("Call audio ended: %s", error)
        finally:
            link.close()

    def close(self) -> None:
        self._closed = True
        for sock in (self._server, self._link):
            if sock:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                sock.close()
