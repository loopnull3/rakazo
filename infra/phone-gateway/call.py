"""One phone call held by the AI: it speaks each sentence of a reply as soon as the model writes it,
and stops as soon as the other person talks over it, the way a person would."""

import asyncio
import json
import logging
import queue
import re
import threading
import time
import urllib.request
from collections.abc import Callable, Iterator

from speech import Mouth

log = logging.getLogger("call")

END = "[END]"
ANSWERED = "[The call was answered. Speak first.]"
SILENT = "[The other person has said nothing for a while.]"
LANGUAGES = {"ko": "Korean", "en": "English", "ja": "Japanese", "zh": "Chinese", "es": "Spanish", "fr": "French", "de": "German"}

# How long the other person must talk over the AI before it stops, so a cough does not cut it off.
BARGE_IN_MS = 400
RING_SECONDS = 50
LISTEN_BYTES = 640  # 40 ms of 8 kHz 16-bit audio
SILENCE_SECONDS = 9
MAX_CALL_SECONDS = 12 * 60


def call_prompt(goal: str, on_behalf_of: str, language: str) -> str:
    who = on_behalf_of.strip() or "the person you work for"
    return f"""You are on a live phone call as {who}'s AI voice assistant, calling on their behalf.
Open with one short sentence saying you are {who}'s AI assistant calling for them, then get to the point. Never claim to be a human.

Goal of this call: {goal.strip()}

This is speech, heard over a phone line:
- One or two short sentences per turn. No lists, markdown, emoji or symbols; write numbers, dates and times the way they are said aloud.
- Speak {LANGUAGES.get(language, language)}, or the other person's language if they use another one.
- Answer what they actually said. If they cut you off, do not repeat yourself; respond to them.
- Do not agree to payments, commitments or personal details beyond the goal; offer to pass the question on instead.
- When the goal is done or they want to end the call, say a short goodbye and then write {END}."""


SENTENCE_END = re.compile(r"(?<!\d)\.(?=\s)|[!?…。！？](?=\s)|\n")


class Sentences:
    """Cuts streamed text into sentences as soon as each one ends."""

    def __init__(self) -> None:
        self.text = ""

    def add(self, delta: str) -> list[str]:
        self.text += delta
        done, start = [], 0
        for match in SENTENCE_END.finditer(self.text):
            done.append(self.text[start : match.end()])
            start = match.end()
        self.text = self.text[start:]
        return [s for s in (speakable(d) for d in done) if s]

    def rest(self) -> list[str]:
        rest, self.text = speakable(self.text), ""
        return [rest] if rest else []


def speakable(text: str) -> str:
    return re.sub(r"\s+", " ", re.sub(r"[*_#`>|~]|\[END\]", "", text)).strip()


class Brain:
    """Streams replies from an OpenAI-compatible chat server, such as llama-server."""

    def __init__(self, url: str, model: str = "", key: str = "") -> None:
        self.url = url.rstrip("/")
        self.key = key
        self.model = model

    def _request(self, path: str, body: dict | None = None):
        headers = {"Content-Type": "application/json"}
        if self.key:
            headers["Authorization"] = f"Bearer {self.key}"
        data = json.dumps(body).encode() if body is not None else None
        return urllib.request.urlopen(urllib.request.Request(self.url + path, data=data, headers=headers), timeout=60)

    def stream(self, messages: list[dict], stop: threading.Event) -> Iterator[str]:
        if not self.model:
            with self._request("/models") as response:
                self.model = json.load(response)["data"][0]["id"]
        body = {
            "model": self.model,
            "messages": messages,
            "stream": True,
            "temperature": 0.6,
            "max_tokens": 300,
            # A call cannot wait for the model to think first.
            "chat_template_kwargs": {"enable_thinking": False},
        }
        with self._request("/chat/completions", body) as response:
            for raw in response:
                if stop.is_set():
                    return
                line = raw.decode(errors="replace").strip()
                if not line.startswith("data:"):
                    continue
                data = line[5:].strip()
                if data == "[DONE]":
                    return
                choices = json.loads(data).get("choices") or [{}]
                delta = (choices[0].get("delta") or {}).get("content")
                if delta:
                    yield delta


class Conversation:
    """The model's side of the call: what was said, and turning replies into line audio."""

    def __init__(self, brain: Brain, speak: Callable[[str], bytes], mouth: Mouth, prompt: str) -> None:
        self.brain = brain
        self.speak = speak
        self.mouth = mouth
        self.messages: list[dict] = [{"role": "system", "content": prompt}]
        self.transcript: list[tuple[str, str]] = []
        self.finished = False

    def compose(self, heard: str | None, event: str | None, stop: threading.Event) -> str:
        """Writes the next reply and queues each sentence on the line as it ends. Returns the reply."""
        if heard:
            self.messages.append({"role": "user", "content": heard})
            self.transcript.append(("Them", heard))
        if event:
            self.messages.append({"role": "user", "content": event})
        reply, sentences = "", Sentences()
        try:
            for delta in self.brain.stream(self.messages, stop):
                reply += delta
                for sentence in sentences.add(delta):
                    if stop.is_set():
                        return reply
                    self.mouth.add(sentence, self.speak(sentence))
            for sentence in sentences.rest():
                if not stop.is_set():
                    self.mouth.add(sentence, self.speak(sentence))
        except Exception:
            log.exception("Could not write a reply")
        return reply

    def settle(self, reply: str, heard: list[str], interrupted: bool) -> None:
        """Keeps what the other person actually heard, so the model knows where it was cut off."""
        said = " ".join(heard) + (" …" if heard else "") if interrupted else speakable(reply)
        if said:
            self.messages.append({"role": "assistant", "content": said})
            self.transcript.append(("AI", said))
        self.finished = not interrupted and END in reply

    def transcript_text(self) -> str:
        return "\n".join(f"{who}: {text}" for who, text in self.transcript)


class Call:
    """Runs one outgoing call on the hands-free link until it ends."""

    def __init__(self, hands_free, open_audio, ears, voice, brain: Brain, number: str, goal: str, on_behalf_of: str,
                 language: str, progress: Callable[[float, str], object] | None = None) -> None:
        self.hands_free = hands_free
        self.open_audio = open_audio
        self.ears = ears
        self.mouth = Mouth()
        self.number = number
        self.progress = progress
        self.conversation = Conversation(brain, voice.say, self.mouth, call_prompt(goal, on_behalf_of, language))
        self.audio_in: queue.Queue[bytes | None] = queue.Queue()
        self.utterances: asyncio.Queue[str] = asyncio.Queue()
        self.stop: threading.Event | None = None
        self.loop: asyncio.AbstractEventLoop | None = None

    def _listen(self) -> None:
        """Hears the line on its own thread and cuts the AI off when the other person talks over it."""
        speech_ms, pending = 0, b""
        while (pcm := self.audio_in.get()) is not None:
            # Line packets are a few milliseconds; voice detection works on longer windows.
            pending += pcm
            if len(pending) < LISTEN_BYTES:
                continue
            said = self.ears.hear(pending)
            speech_ms = speech_ms + len(pending) // 16 if self.ears.speaking else 0
            pending = b""
            stop = self.stop
            if speech_ms >= BARGE_IN_MS and stop and not stop.is_set():
                stop.set()
                self.mouth.stop()
            for text in said:
                assert self.loop
                self.loop.call_soon_threadsafe(self.utterances.put_nowait, text)

    async def _turn(self, call_state, heard: str | None, event: str | None = None) -> None:
        assert self.loop
        stop = threading.Event()
        self.stop = stop
        self.mouth.take_heard()
        reply = await self.loop.run_in_executor(None, self.conversation.compose, heard, event, stop)
        while self.mouth.busy and not stop.is_set() and not call_state.ended.is_set():
            await asyncio.sleep(0.05)
        self.stop = None
        self.conversation.settle(reply, self.mouth.take_heard(), interrupted=stop.is_set())

    async def _report(self, started: float) -> None:
        while self.progress:
            await asyncio.sleep(15)
            elapsed = time.monotonic() - started
            await self.progress(elapsed, f"On the call for {int(elapsed // 60)}:{int(elapsed % 60):02d}")

    async def run(self) -> str:
        self.loop = asyncio.get_running_loop()
        audio = self.open_audio(self.audio_in.put, self.mouth.pull)
        listener = threading.Thread(target=self._listen, name="call-ears", daemon=True)
        listener.start()
        started = time.monotonic()
        reporter = asyncio.create_task(self._report(started))
        state = None
        outcome = "ended"
        try:
            state = await self.hands_free.dial(self.number)
            while not state.answered and not state.ended.is_set() and time.monotonic() - started < RING_SECONDS:
                await asyncio.sleep(0.2)
            if not state.answered:
                return f"Call to {self.number}: not answered."
            await asyncio.sleep(1.5)
            # Most phones open the audio themselves; some wait for the hands-free to.
            if not audio.connected.is_set():
                await self.loop.run_in_executor(None, audio.connect)
            answered_at = time.monotonic()
            await self._turn(state, None, ANSWERED)
            silences = 0
            while not state.ended.is_set() and not self.conversation.finished:
                if time.monotonic() - answered_at > MAX_CALL_SECONDS:
                    outcome = "ended at the time limit"
                    break
                try:
                    heard = await asyncio.wait_for(self.utterances.get(), SILENCE_SECONDS)
                except TimeoutError:
                    silences += 1
                    if silences > 2:
                        outcome = "ended after the other person stayed silent"
                        break
                    await self._turn(state, None, SILENT)
                    continue
                silences = 0
                while not self.utterances.empty():
                    heard += " " + self.utterances.get_nowait()
                await self._turn(state, heard)
            if state.ended.is_set() and not self.conversation.finished:
                outcome = "the other person hung up"
            elif self.conversation.finished:
                await asyncio.sleep(0.6)
            return f"Call to {self.number}: {outcome} after {int(time.monotonic() - answered_at)} seconds.\n\nTranscript:\n{self.conversation.transcript_text()}"
        finally:
            if self.stop:
                self.stop.set()
            reporter.cancel()
            if state and not state.ended.is_set():
                await self.hands_free.hang_up()
            audio.close()
            self.audio_in.put(None)
