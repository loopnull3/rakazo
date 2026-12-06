import asyncio
import threading
import time
import unittest

import numpy as np

import call as call_module
from call import END, Conversation, Sentences, call_prompt
from hfp import CallState, indicator_names, parse_line, phone_number
from obex import Contact, bmessage, find, parse_vcards
from speech import Mouth, resample


class HandsFreeTest(unittest.TestCase):
    def test_reads_phone_lines(self):
        self.assertEqual(parse_line("+CIEV: 2,1"), ("+CIEV", ["2", "1"]))
        self.assertEqual(parse_line("OK"), ("OK", []))
        self.assertEqual(parse_line('+CLIP: "01012345678",129'), ("+CLIP", ["01012345678", "129"]))
        names = indicator_names('+CIND: ("service",(0,1)),("call",(0,1)),("callsetup",(0-3)),("battchg",(0-5))')
        self.assertEqual(names, ["service", "call", "callsetup", "battchg"])
        self.assertEqual(phone_number("010-1234 5678"), "01012345678")
        self.assertEqual(phone_number("+82 10-1234-5678"), "+821012345678")
        with self.assertRaises(ValueError):
            phone_number("엄마")

    def test_follows_a_call_until_it_ends(self):
        async def run():
            answered = CallState()
            for name, value in [("callsetup", 2), ("callsetup", 3), ("call", 1), ("callsetup", 0)]:
                answered.update(name, value)
            self.assertTrue(answered.answered)
            self.assertFalse(answered.ended.is_set())
            answered.update("call", 0)
            self.assertTrue(answered.ended.is_set())

            busy = CallState()
            busy.update("call_setup", 2)
            busy.update("call_setup", 0)
            self.assertFalse(busy.answered)
            self.assertTrue(busy.ended.is_set())

        asyncio.run(run())


class ObexTest(unittest.TestCase):
    def test_writes_an_sms_bmessage(self):
        text = bmessage("01012345678", "늦어요\n먼저 드세요")
        message = "BEGIN:MSG\r\n늦어요\r\n먼저 드세요\r\nEND:MSG\r\n"
        self.assertIn(f"LENGTH:{len(message.encode())}\r\n{message}END:BBODY", text)
        self.assertIn("TEL:01012345678", text)

    def test_reads_phone_contacts(self):
        vcards = (
            "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:엄마\r\nTEL;TYPE=CELL:010-1111-2222\r\nEND:VCARD\r\n"
            "BEGIN:VCARD\r\nVERSION:2.1\r\nN;CHARSET=UTF-8;ENCODING=QUOTED-PRINTABLE:=EA=B9=80;=EC=B2=A0=EC=88=98\r\n"
            "TEL:010-3333-4444\r\nTEL:02-555-6666\r\nEND:VCARD\r\n"
            "BEGIN:VCARD\r\nVERSION:3.0\r\nFN:No number\r\nEND:VCARD\r\n"
        )
        contacts = parse_vcards(vcards)
        self.assertEqual(contacts, [Contact("엄마", ["010-1111-2222"]), Contact("철수 김", ["010-3333-4444", "02-555-6666"])])
        people = [Contact("엄마 회사", ["1"]), Contact("엄마", ["2"]), Contact("아빠", ["3"])]
        self.assertEqual([c.name for c in find(people, "엄마")], ["엄마", "엄마 회사"])


class SpeechTest(unittest.TestCase):
    def test_resamples_between_line_and_model_rates(self):
        tone = np.sin(np.arange(8000) / 8000 * 2 * np.pi * 440).astype(np.float32)
        self.assertEqual(len(resample(tone, 8000, 16000)), 16000)
        self.assertEqual(len(resample(resample(tone, 8000, 16000), 16000, 8000)), 8000)

    def test_counts_only_sentences_played_to_the_end(self):
        mouth = Mouth()
        mouth.add("One.", b"\1" * 10)
        mouth.add("Two.", b"\2" * 10)
        self.assertEqual(mouth.pull(14), b"\1" * 10 + b"\2" * 4)
        mouth.stop()
        self.assertEqual(mouth.pull(4), bytes(4))
        self.assertEqual(mouth.take_heard(), ["One."])


class ConversationTest(unittest.TestCase):
    def test_cuts_streamed_text_into_spoken_sentences(self):
        sentences = Sentences()
        said = []
        for delta in ["안녕하세요. 내일 3.", "5시에 **예약** 되나요? 네", "\n감사합니다", f" {END}"]:
            said += sentences.add(delta)
        said += sentences.rest()
        self.assertEqual(said, ["안녕하세요.", "내일 3.5시에 예약 되나요?", "네", "감사합니다"])

    def test_remembers_only_what_was_heard_when_cut_off(self):
        brain = FakeBrain([["Hello. I am an AI ", "assistant. Can we book for two?"]])
        mouth = Mouth()
        talk = Conversation(brain, lambda text: text.encode(), mouth, call_prompt("Book a table", "Tiger", "ko"))
        reply = talk.compose(None, call_module.ANSWERED, threading.Event())
        self.assertEqual([item[0] for item in mouth.queue], ["Hello.", "I am an AI assistant.", "Can we book for two?"])
        mouth.pull(len("Hello.") + 3)
        mouth.stop()
        talk.settle(reply, mouth.take_heard(), interrupted=True)
        self.assertEqual(talk.messages[-1], {"role": "assistant", "content": "Hello. …"})
        self.assertFalse(talk.finished)
        self.assertIn("Tiger's AI voice assistant", talk.messages[0]["content"])


class FakeBrain:
    def __init__(self, replies):
        self.replies = list(replies)
        self.seen = []

    def stream(self, messages, stop):
        self.seen.append([m["content"] for m in messages])
        for delta in self.replies.pop(0):
            if stop.is_set():
                return
            time.sleep(0.01)
            yield delta


class FakeVoice:
    # 20 ms of line audio per character, about the pace of speech.
    def say(self, text):
        return b"\1" * (320 * len(text))


class FakeHandsFree:
    def __init__(self):
        self.hung_up = False
        self.state = None

    async def dial(self, number):
        self.state = CallState()
        asyncio.get_running_loop().call_later(0.05, self.state.update, "call", 1)
        return self.state

    async def hang_up(self):
        self.hung_up = True


class FakeLine:
    """Plays the mouth in real time and hands the ears 10 ms packets."""

    def __init__(self, listen, speak):
        self.connected = threading.Event()
        self.connected.set()
        self.closed = False
        self.listen, self.speak = listen, speak
        threading.Thread(target=self.run, daemon=True).start()

    def run(self):
        while not self.closed:
            self.listen(bytes(160))
            self.speak(160)
            time.sleep(0.01)

    def connect(self):
        pass

    def close(self):
        self.closed = True


class FakeEars:
    """The other person: once [cue] holds, talks for [talk_ms], then is heard saying [words]."""

    def __init__(self, cue, talk_ms, words):
        self.cue, self.talk_ms, self.words = cue, talk_ms, list(words)
        self.speaking = False
        self.talked = 0

    def hear(self, pcm):
        if self.words and (self.talked or self.cue()):
            self.speaking = True
            self.talked += len(pcm) // 16
            if self.talked >= self.talk_ms:
                self.speaking, self.talked = False, 0
                return [self.words.pop(0)]
        return []


class CallTest(unittest.TestCase):
    def setUp(self):
        self.saved = (call_module.SILENCE_SECONDS,)
        call_module.SILENCE_SECONDS = 2

    def tearDown(self):
        (call_module.SILENCE_SECONDS,) = self.saved

    def test_stops_talking_when_cut_off_and_hangs_up_after_goodbye(self):
        brain = FakeBrain([
            ["Hello, this is Tiger's AI assistant. ", "I am calling about tomorrow's booking. ", "Is seven still fine?"],
            ["Sure, take your time.", " Bye for now. ", END],
        ])
        hands_free = FakeHandsFree()
        mouth_holder = {}

        def opener(listen, speak):
            return FakeLine(listen, speak)

        # The other person talks over the AI once its first sentence is out.
        def cue():
            heard = mouth_holder["call"].mouth.heard
            return bool(heard)

        ears = FakeEars(cue, talk_ms=600, words=["Sorry, one moment please"])
        call = call_module.Call(hands_free, opener, ears, FakeVoice(), brain, "01012345678", "Confirm the booking", "Tiger", "en")
        mouth_holder["call"] = call
        result = asyncio.run(call.run())

        self.assertTrue(hands_free.hung_up)
        lines = result.split("Transcript:\n")[1].splitlines()
        self.assertEqual(lines[0], "AI: Hello, this is Tiger's AI assistant. …")
        self.assertEqual(lines[1], "Them: Sorry, one moment please")
        self.assertEqual(lines[2], "AI: Sure, take your time. Bye for now.")
        # The model saw where it was cut off before answering.
        self.assertEqual(brain.seen[1][-2:], ["Hello, this is Tiger's AI assistant. …", "Sorry, one moment please"])


if __name__ == "__main__":
    unittest.main()
