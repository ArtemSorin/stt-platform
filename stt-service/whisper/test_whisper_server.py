import io
import json
import socket
import threading
import unittest
import urllib.error
import urllib.request
import wave
from email import policy
from email.parser import BytesParser
from http.server import ThreadingHTTPServer

from server import Handler, MAX_PCM, group_words, transcribe_raw


def fragment(text, start, end, probability=0.9):
    return {"word": text, "start": start, "end": end, "probability": probability}


class AdapterTest(unittest.TestCase):
    def test_subwords_and_punctuation_have_real_word_timestamps(self):
        doc = {"segments": [{"words": [fragment(" Р”РѕР±", .1, .2), fragment("СЂС‹Р№", .2, .4, .6),
                                       fragment(",", -.01, -.01), fragment(" РґРµРЅСЊ", .6, .9),
                                       fragment("!", .9, .92), fragment(" C", 1, 1.1),
                                       fragment("++", 1.1, 1.2)]}]}
        words = group_words(doc, 2)
        self.assertEqual(["Р”РѕР±СЂС‹Р№,", "РґРµРЅСЊ!", "C++"], [word["word"] for word in words])
        self.assertEqual((.1, .4, .6), tuple(words[0][key] for key in ("start", "end", "confidence")))
        self.assertEqual((1, 1.2), (words[-1]["start"], words[-1]["end"]))

    def test_retains_native_segment_surface_without_changing_word_times(self):
        doc = {"segments": [{"text": "«Добрый день!» — Да.", "words": [
            fragment(" доб", .1, .2), fragment("рый", .2, .4),
            fragment(" день", .6, .9), fragment(" да", 1.2, 1.3)]}]}
        words = group_words(doc, 2)
        self.assertEqual("«Добрый день!» — Да.", " ".join(row["word"] for row in words))
        self.assertEqual([(.1, .4), (.6, .9), (1.2, 1.3)],
                         [(word["start"], word["end"]) for word in words])

    def test_detached_native_marks_use_typographic_spacing(self):
        doc = {"segments": [{"text": "Он сказал : « Да ! » — Готово .", "words": [
            fragment(" он", .1, .2), fragment(" сказал", .2, .4),
            fragment(" да", .6, .9), fragment(" готово", 1.2, 1.3)]}]}
        words = group_words(doc, 2)
        self.assertEqual("Он сказал: «Да!» — Готово.", " ".join(row["word"] for row in words))
        self.assertEqual((.6, .9), (words[2]["start"], words[2]["end"]))

    def test_preserves_detached_bpe_punctuation_but_not_lexical_mismatch(self):
        doc = {"segments": [{"text": "Добрый вечер!", "words": [
            fragment(" Добрый", .2, .4), fragment(" —", -.01, -.01),
            fragment(" день", .5, .8), fragment("!", .8, .9)]}]}
        words = group_words(doc, 2)
        self.assertEqual("Добрый — день!", " ".join(row["word"] for row in words))
        self.assertEqual([(.2, .4), (.5, .9)], [(word["start"], word["end"]) for word in words])

    def test_clips_native_padding_and_rejects_text_without_timestamps(self):
        doc = {"segments": [{"words": [fragment(" РґР°", .2, 1.2)]}]}
        self.assertEqual(group_words(doc, .9)[0]["end"], .9)
        self.assertEqual([], group_words({"segments": [], "text": ""}, 1))
        with self.assertRaisesRegex(ValueError, "no usable"):
            group_words({"segments": [{"words": [{"word": "РґР°"}]}], "text": "РґР°"}, 1)

    def test_upstream_request_is_mono_pcm16_wave_and_never_uses_vad(self):
        pcm = b"\x05\x00" * 16000
        fixture = {"segments": [{"words": [fragment(" РґР°", .2, .3)]}]}

        def opener(request, timeout):
            data = (f"Content-Type: {request.headers['Content-type']}\r\n"
                    "MIME-Version: 1.0\r\n\r\n").encode() + request.data
            message = BytesParser(policy=policy.default).parsebytes(data)
            fields = {part.get_param("name", header="content-disposition"): part.get_payload(decode=True)
                      for part in message.iter_parts()}
            self.assertEqual(set(fields), {"response_format", "token_timestamps", "file"})
            self.assertEqual(fields["response_format"], b"verbose_json")
            self.assertEqual(fields["token_timestamps"], b"true")
            with wave.open(io.BytesIO(fields["file"]), "rb") as wav:
                self.assertEqual((1, 2, 16000), (wav.getnchannels(), wav.getsampwidth(), wav.getframerate()))
                self.assertEqual(pcm, wav.readframes(16000))
            return io.BytesIO(json.dumps(fixture).encode())

        self.assertEqual("РґР°", transcribe_raw(pcm, opener)[0]["word"])


class StubBackend:
    def poll(self):
        return None


class HttpTest(unittest.TestCase):
    def setUp(self):
        class FakeHandler(Handler):
            native = StubBackend()
            recognize = staticmethod(lambda data: [{"word": "РґР°", "start": 0, "end": .1}])

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), FakeHandler)
        self.thread = threading.Thread(target=self.server.serve_forever)
        self.thread.start()
        self.base = f"http://127.0.0.1:{self.server.server_port}"

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    def request(self, route, data=None):
        with urllib.request.urlopen(self.base + route, data=data, timeout=3) as reply:
            return json.load(reply)

    def test_health_and_both_java_routes(self):
        self.assertEqual({"status": "ok"}, self.request("/health"))
        for route in ("/transcribe-json", "/transcribe-json-vad"):
            self.assertEqual("РґР°", self.request(route, b"\x02\x00" * 1600)["words"][0]["word"])
            self.assertEqual([], self.request(route, bytes(1600))["words"])

    def test_malformed_and_oversized_pcm(self):
        with self.assertRaises(urllib.error.HTTPError) as error:
            self.request("/transcribe-json", b"x")
        self.assertEqual(400, error.exception.code)
        # Header-only request tests early rejection without flooding a closed socket.
        with socket.create_connection(("127.0.0.1", self.server.server_port), timeout=3) as sock:
            sock.sendall(f"POST /transcribe-json HTTP/1.1\r\nHost: localhost\r\nContent-Length: {MAX_PCM + 2}\r\n\r\n".encode())
            self.assertIn(b" 413 ", sock.recv(4096).split(b"\r\n", 1)[0])


if __name__ == "__main__":
    unittest.main()
