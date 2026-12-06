"""Texts and contacts over Bluetooth, through BlueZ's obexd on the session bus: MAP sends an SMS from
the phone, PBAP reads its contacts."""

import asyncio
import os
import re
import shutil
import subprocess
import tempfile
from dataclasses import dataclass

from dbus_next import BusType, Variant
from dbus_next.aio import MessageBus

OBEX = "org.bluez.obex"


@dataclass
class Contact:
    name: str
    numbers: list[str]


def bmessage(number: str, text: str) -> str:
    """An SMS in the bMessage format MAP pushes (MAP 1.2, section 3.1.3)."""
    body = text.replace("\r\n", "\n").replace("\n", "\r\n")
    message = f"BEGIN:MSG\r\n{body}\r\nEND:MSG\r\n"
    return (
        "BEGIN:BMSG\r\nVERSION:1.0\r\nSTATUS:READ\r\nTYPE:SMS_GSM\r\nFOLDER:telecom/msg/outbox\r\n"
        "BEGIN:BENV\r\nBEGIN:VCARD\r\nVERSION:2.1\r\nN:\r\n"
        f"TEL:{number}\r\nEND:VCARD\r\n"
        f"BEGIN:BBODY\r\nCHARSET:UTF-8\r\nLENGTH:{len(message.encode())}\r\n{message}"
        "END:BBODY\r\nEND:BENV\r\nEND:BMSG\r\n"
    )


def _unfold(vcards: str) -> list[str]:
    return re.sub(r"\r?\n[ \t]", "", vcards).splitlines()


def _value(line: str) -> str:
    head, _, value = line.partition(":")
    if "ENCODING=QUOTED-PRINTABLE" in head.upper():
        import quopri

        charset = re.search(r"CHARSET=([\w-]+)", head, re.I)
        value = quopri.decodestring(value.encode()).decode(charset.group(1) if charset else "utf-8", "replace")
    return value.replace("\\,", ",").replace("\\;", ";").strip()


def parse_vcards(vcards: str) -> list[Contact]:
    contacts = []
    name, numbers = "", []
    for line in _unfold(vcards):
        key = line.split(":", 1)[0].split(";", 1)[0].upper()
        if key == "BEGIN":
            name, numbers = "", []
        elif key == "FN":
            name = _value(line)
        elif key == "N" and not name:
            parts = [part for part in _value(line).split(";") if part]
            name = " ".join(reversed(parts[:2])) if parts else ""
        elif key == "TEL":
            number = _value(line)
            if number and number not in numbers:
                numbers.append(number)
        elif key == "END" and numbers:
            contacts.append(Contact(name or numbers[0], numbers))
    return contacts


def find(contacts: list[Contact], query: str) -> list[Contact]:
    """Contacts whose name holds [query], ignoring spaces and case; exact names first."""
    wanted = re.sub(r"\s", "", query).lower()
    matches = [c for c in contacts if wanted and wanted in re.sub(r"\s", "", c.name).lower()]
    return sorted(matches, key=lambda c: (re.sub(r"\s", "", c.name).lower() != wanted, len(c.name)))


class Obex:
    def __init__(self, phone_address: str) -> None:
        self.phone_address = phone_address
        self.bus: MessageBus | None = None
        self.contacts: list[Contact] | None = None

    async def start(self) -> None:
        self.bus = await MessageBus(bus_type=BusType.SESSION).connect()
        names = await self._call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "list_activatable_names")
        running = await self._call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "list_names")
        if OBEX not in names and OBEX not in running:
            # A session without D-Bus activation for obexd, such as dbus-run-session on a server.
            path = next((p for p in ("/usr/libexec/bluetooth/obexd", "/usr/lib/bluetooth/obexd") if os.path.exists(p)), None)
            path = path or shutil.which("obexd")
            if not path:
                raise RuntimeError("obexd is not installed; install bluez-obex (or bluez on Arch)")
            subprocess.Popen([path, "--nodetach"], env=os.environ.copy())
            await asyncio.sleep(1)

    async def _call(self, service: str, path: str, interface: str, name: str, *args):
        assert self.bus
        introspection = await self.bus.introspect(service, path)
        proxy = self.bus.get_proxy_object(service, path, introspection).get_interface(interface)
        return await getattr(proxy, f"call_{name}")(*args)

    async def _session(self, target: str) -> str:
        return await self._call(OBEX, "/org/bluez/obex", "org.bluez.obex.Client1", "create_session",
                                self.phone_address, {"Target": Variant("s", target)})

    async def _close(self, session: str) -> None:
        await self._call(OBEX, "/org/bluez/obex", "org.bluez.obex.Client1", "remove_session", session)

    async def _finish(self, transfer: str, timeout: float = 60) -> None:
        for _ in range(int(timeout * 5)):
            status = await self._call(OBEX, transfer, "org.freedesktop.DBus.Properties", "get",
                                      "org.bluez.obex.Transfer1", "Status")
            if status.value == "complete":
                return
            if status.value == "error":
                raise RuntimeError("The phone refused the transfer; allow message and contact access for this computer in its Bluetooth settings")
            await asyncio.sleep(0.2)
        raise TimeoutError("The phone did not finish the transfer")

    async def send_text(self, number: str, text: str) -> None:
        session = await self._session("map")
        try:
            with tempfile.NamedTemporaryFile("w", suffix=".bmsg", delete=False, encoding="utf-8", newline="") as file:
                file.write(bmessage(number, text))
            try:
                transfer, _ = await self._call(OBEX, session, "org.bluez.obex.MessageAccess1", "push_message",
                                               file.name, "telecom/msg/outbox", {"Charset": Variant("s", "utf8")})
                await self._finish(transfer)
            finally:
                os.unlink(file.name)
        finally:
            await self._close(session)

    async def load_contacts(self) -> list[Contact]:
        session = await self._session("pbap")
        try:
            await self._call(OBEX, session, "org.bluez.obex.PhonebookAccess1", "select", "int", "pb")
            transfer, properties = await self._call(
                OBEX, session, "org.bluez.obex.PhonebookAccess1", "pull_all", "",
                {"Format": Variant("s", "vcard30"), "Fields": Variant("as", ["VERSION", "FN", "N", "TEL"])},
            )
            await self._finish(transfer)
            path = properties["Filename"].value
            try:
                with open(path, encoding="utf-8", errors="replace") as file:
                    self.contacts = parse_vcards(file.read())
            finally:
                os.unlink(path)
            return self.contacts
        finally:
            await self._close(session)

    async def find_contact(self, query: str) -> list[Contact]:
        contacts = self.contacts if self.contacts is not None else await self.load_contacts()
        found = find(contacts, query)
        if not found and self.contacts is not None:
            # Someone added since the last read.
            found = find(await self.load_contacts(), query)
        return found
