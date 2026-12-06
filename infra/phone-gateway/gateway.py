"""Rakazo phone gateway: lets bots text and call from your own phone. This computer pairs with the
phone over Bluetooth like a car kit, and offers the phone to Rakazo as an MCP server.

Settings come from the environment (see docs/self-host-phone-gateway.md):

  PHONE_ADDRESS   the phone's Bluetooth address, e.g. 12:34:56:78:9A:BC (required)
  GATEWAY_TOKEN   the bearer token Rakazo sends (required)
  CALL_MODEL_URL  OpenAI-compatible server that holds calls, e.g. http://192.168.0.20:8080/v1
  CALL_MODEL, CALL_MODEL_KEY, CALL_LANGUAGE (ko), CALL_VOICE (0-9), OWNER_NAME
  ADAPTER (hci0), HOST (0.0.0.0), PORT (8790), MODELS_DIR (./models)
"""

import asyncio
import hmac
import logging
import os
import sys
from pathlib import Path

import uvicorn
from dbus_next import BusType
from dbus_next.aio import MessageBus
from mcp.server.mcpserver import Context, MCPServer
from mcp.server.mcpserver.exceptions import ToolError
from mcp.types import ToolAnnotations

from call import Brain, Call
from hfp import HandsFree, Sco, phone_number
from obex import Obex
from speech import Ears, Voice

log = logging.getLogger("gateway")


def setting(name: str, default: str | None = None) -> str:
    value = os.environ.get(name, default)
    if value is None:
        sys.exit(f"Set {name}; see docs/self-host-phone-gateway.md")
    return value


class BearerToken:
    """Refuses requests without the gateway's token."""

    def __init__(self, app, token: str) -> None:
        self.app = app
        self.expected = f"Bearer {token}".encode()

    async def __call__(self, scope, receive, send) -> None:
        if scope["type"] == "http":
            given = dict(scope["headers"]).get(b"authorization", b"")
            if not hmac.compare_digest(given, self.expected):
                await send({"type": "http.response.start", "status": 401, "headers": [(b"content-type", b"text/plain")]})
                await send({"type": "http.response.body", "body": b"Unauthorized"})
                return
        await self.app(scope, receive, send)


def build_server(hands_free: HandsFree, obex: Obex, ears: Ears, voice: Voice, brain: Brain) -> MCPServer:
    server = MCPServer(
        name="Phone",
        instructions="Texts and calls from the user's own phone and number, and reads its contacts.",
    )
    calling = asyncio.Lock()
    language = os.environ.get("CALL_LANGUAGE", "ko")
    owner = os.environ.get("OWNER_NAME", "")

    @server.tool(annotations=ToolAnnotations(readOnlyHint=True), structured_output=False)
    async def find_contact(name: str) -> str:
        """Finds people in the phone's contacts by name and returns their numbers."""
        found = await explained(obex.find_contact(name))
        if not found:
            return f"No contact matches {name!r}."
        return "\n".join(f"{c.name}: {', '.join(c.numbers)}" for c in found[:10])

    @server.tool(annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=False, openWorldHint=True), structured_output=False)
    async def send_text_message(phone_number_or_name: str, text: str) -> str:
        """Sends an SMS from the user's phone number. Give a number, or a contact name."""
        number = await resolve(phone_number_or_name)
        await explained(obex.send_text(number, text))
        return f"Sent to {number}."

    @server.tool(annotations=ToolAnnotations(readOnlyHint=False, destructiveHint=False, openWorldHint=True), structured_output=False)
    async def place_call(phone_number_or_name: str, goal: str, ctx: Context, on_behalf_of: str = "") -> str:
        """Calls a number or contact from the user's phone. An AI voice holds the conversation for
        the user: it says it is their AI assistant, pursues the goal, and hangs up when done. Waits
        until the call ends (up to about 12 minutes) and returns the transcript.

        goal: what to say or find out, with every detail the voice may need (names, times, numbers).
        on_behalf_of: the user's name, as the other person should hear it."""
        number = await resolve(phone_number_or_name)
        if calling.locked():
            return "The phone is already on a call; try again when it ends."
        async with calling:
            ears.reset()

            def open_audio(listen, speak):
                return Sco(hands_free.adapter_address, hands_free.phone_address, listen, speak)

            call = Call(hands_free, open_audio, ears, voice, brain, number, goal, on_behalf_of or owner, language,
                        progress=lambda done, message: ctx.report_progress(done, None, message))
            return await explained(call.run())

    async def resolve(target: str) -> str:
        try:
            return phone_number(target)
        except ValueError:
            found = await explained(obex.find_contact(target))
            if not found:
                raise ToolError(f"No contact matches {target!r}; give a phone number.")
            if len(found) > 1 and found[0].name.replace(" ", "") != target.replace(" ", ""):
                names = ", ".join(c.name for c in found[:5])
                raise ToolError(f"{target!r} matches several contacts ({names}); say which one.")
            return phone_number(found[0].numbers[0])

    async def explained(work):
        """Bluetooth and phone failures reach the bot in words it can pass on."""
        try:
            return await work
        except (RuntimeError, TimeoutError, OSError, ValueError) as error:
            raise ToolError(str(error) or type(error).__name__) from error

    return server


async def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(name)s %(message)s")
    phone = setting("PHONE_ADDRESS")
    token = setting("GATEWAY_TOKEN")
    models = Path(setting("MODELS_DIR", str(Path(__file__).parent / "models")))
    language = os.environ.get("CALL_LANGUAGE", "ko")
    brain = Brain(setting("CALL_MODEL_URL"), os.environ.get("CALL_MODEL", ""), os.environ.get("CALL_MODEL_KEY", ""))

    log.info("Loading speech models from %s", models)
    ears = Ears(models, language)
    voice = Voice(models, language, speaker=int(os.environ.get("CALL_VOICE", "0")))

    bus = await MessageBus(bus_type=BusType.SYSTEM, negotiate_unix_fd=True).connect()
    hands_free = HandsFree(phone, os.environ.get("ADAPTER", "hci0"))
    await hands_free.start(bus)
    obex = Obex(phone)
    await obex.start()

    host = os.environ.get("HOST", "0.0.0.0")
    app = build_server(hands_free, obex, ears, voice, brain).streamable_http_app(host=host)
    config = uvicorn.Config(BearerToken(app, token), host=host, port=int(os.environ.get("PORT", "8790")), log_level="warning")
    log.info("Serving the phone at http://%s:%s/mcp", host, config.port)
    await uvicorn.Server(config).serve()


if __name__ == "__main__":
    asyncio.run(main())
