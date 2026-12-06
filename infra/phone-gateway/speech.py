"""Hearing and speaking on a phone line: voice detection and SenseVoice turn the other person's
8 kHz audio into text, and Supertonic turns replies into 8 kHz audio. Everything runs offline."""

import collections
import threading
from pathlib import Path

import numpy as np

LINE_RATE = 8000
MODEL_RATE = 16000


def resample(samples: np.ndarray, source: int, target: int) -> np.ndarray:
    """Float samples at another rate; going down, a low-pass keeps what the line cannot carry out."""
    if source == target or len(samples) == 0:
        return samples.astype(np.float32)
    if target < source:
        cutoff = 0.45 * target / source
        taps = np.arange(63) - 31
        kernel = 2 * cutoff * np.sinc(2 * cutoff * taps) * np.hamming(63)
        samples = np.convolve(samples, kernel / kernel.sum(), mode="same")
    count = int(len(samples) * target / source)
    times = np.arange(count) * (source / target)
    return np.interp(times, np.arange(len(samples)), samples).astype(np.float32)


def pcm_to_float(pcm: bytes) -> np.ndarray:
    return np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768


def float_to_pcm(samples: np.ndarray) -> bytes:
    return (np.clip(samples, -1, 1) * 32767).astype("<i2").tobytes()


class Ears:
    """Finds where the other person speaks and what they said. Not thread-safe: one thread feeds it."""

    def __init__(self, models: Path, language: str = "ko", threads: int = 2) -> None:
        import sherpa_onnx

        sense_voice = models / "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17"
        self.recognizer = sherpa_onnx.OfflineRecognizer.from_sense_voice(
            model=str(sense_voice / "model.int8.onnx"),
            tokens=str(sense_voice / "tokens.txt"),
            num_threads=threads,
            language=language,
            use_itn=True,
        )
        config = sherpa_onnx.VadModelConfig()
        config.silero_vad.model = str(models / "silero_vad.onnx")
        config.silero_vad.min_silence_duration = 0.5
        config.silero_vad.min_speech_duration = 0.25
        config.silero_vad.max_speech_duration = 20
        config.sample_rate = MODEL_RATE
        self.window = config.silero_vad.window_size
        self.vad = sherpa_onnx.VoiceActivityDetector(config, buffer_size_in_seconds=60)
        self.pending = np.zeros(0, dtype=np.float32)

    def reset(self) -> None:
        """Forgets the previous call."""
        self.vad.reset()
        self.pending = np.zeros(0, dtype=np.float32)

    def hear(self, line_pcm: bytes) -> list[str]:
        """Adds line audio; returns what was said in each utterance that just ended."""
        self.pending = np.concatenate([self.pending, resample(pcm_to_float(line_pcm), LINE_RATE, MODEL_RATE)])
        while len(self.pending) >= self.window:
            self.vad.accept_waveform(self.pending[: self.window])
            self.pending = self.pending[self.window :]
        said = []
        while not self.vad.empty():
            stream = self.recognizer.create_stream()
            stream.accept_waveform(MODEL_RATE, self.vad.front.samples)
            self.vad.pop()
            self.recognizer.decode_stream(stream)
            text = stream.result.text.strip()
            if text:
                said.append(text)
        return said

    @property
    def speaking(self) -> bool:
        return self.vad.is_speech_detected()


class Voice:
    """Supertonic 3, which speaks Korean and 30 other languages offline."""

    def __init__(self, models: Path, language: str = "ko", speaker: int = 0, speed: float = 1.1, threads: int = 2) -> None:
        import sherpa_onnx

        root = models / "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"
        config = sherpa_onnx.OfflineTtsConfig(
            model=sherpa_onnx.OfflineTtsModelConfig(
                supertonic=sherpa_onnx.OfflineTtsSupertonicModelConfig(
                    duration_predictor=str(root / "duration_predictor.int8.onnx"),
                    text_encoder=str(root / "text_encoder.int8.onnx"),
                    vector_estimator=str(root / "vector_estimator.int8.onnx"),
                    vocoder=str(root / "vocoder.int8.onnx"),
                    tts_json=str(root / "tts.json"),
                    unicode_indexer=str(root / "unicode_indexer.bin"),
                    voice_style=str(root / "voice.bin"),
                ),
                num_threads=threads,
                provider="cpu",
            )
        )
        if not config.validate():
            raise ValueError(f"The voice model in {root} is incomplete")
        self.tts = sherpa_onnx.OfflineTts(config)
        self.config = sherpa_onnx.GenerationConfig()
        self.config.sid = speaker
        self.config.speed = speed
        self.config.num_steps = 5
        self.config.extra["lang"] = language
        self.lock = threading.Lock()

    def say(self, text: str) -> bytes:
        """Line PCM for [text]."""
        with self.lock:
            audio = self.tts.generate(text, self.config)
        return float_to_pcm(resample(np.asarray(audio.samples, dtype=np.float32), audio.sample_rate, LINE_RATE))


class Mouth:
    """What is waiting to be spoken on the line, sentence by sentence, so an interruption knows
    which sentences the other person heard. Thread-safe."""

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.queue: collections.deque[list] = collections.deque()  # [text, pcm, sent bytes]
        self.heard: list[str] = []

    def add(self, text: str, pcm: bytes) -> None:
        with self.lock:
            self.queue.append([text, pcm, 0])

    def pull(self, size: int) -> bytes:
        """The next [size] bytes for the line, silence when nothing is waiting."""
        out = bytearray()
        with self.lock:
            while len(out) < size and self.queue:
                item = self.queue[0]
                take = item[1][item[2] : item[2] + size - len(out)]
                out += take
                item[2] += len(take)
                if item[2] >= len(item[1]):
                    self.heard.append(item[0])
                    self.queue.popleft()
        return bytes(out) + bytes(size - len(out))

    @property
    def busy(self) -> bool:
        with self.lock:
            return bool(self.queue)

    def stop(self) -> None:
        """Drops what was not said yet; a sentence cut midway counts as not heard."""
        with self.lock:
            self.queue.clear()

    def take_heard(self) -> list[str]:
        with self.lock:
            heard, self.heard = self.heard, []
            return heard
