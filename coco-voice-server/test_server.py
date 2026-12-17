#!/usr/bin/env python3
"""Tests for the Coco voice server. Stdlib only, no audio hardware, no keys.

Starts the real server on ephemeral loopback ports and drives it with a
raw-socket phone client: framing, auth, trigger -> ring -> answer ->
speak -> transcript -> voice_allow -> end, plus the tier rules and the
push-to-talk flow.
"""

import base64
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time
import unittest
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
SERVER = os.path.join(HERE, "server.py")
TOKEN = "test-token-for-local-tests-only"
HTTP_PORT = 18731


def http(method, path, body=None, token=TOKEN, port=HTTP_PORT):
    headers = {"Content-Type": "application/json"}
    if token is not None:   # token=None sends no Authorization header at all
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}{path}",
        data=json.dumps(body).encode() if body is not None else None,
        headers=headers,
        method=method)
    try:
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode())


class Phone:
    """Minimal raw-socket phone client speaking the coco-call framing."""

    def __init__(self):
        self.sock = socket.create_connection(("127.0.0.1", HTTP_PORT + 1), timeout=5)
        self.sock.settimeout(5)
        self.buf = b""
        self.received = []
        self.pcm = bytearray()
        self._reader = threading.Thread(target=self._read_loop, daemon=True)

    def _read_exact(self, n):
        while len(self.buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise ConnectionError("closed")
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def _read_loop(self):
        try:
            while True:
                kind, length = struct.unpack(">BI", self._read_exact(5))
                payload = self._read_exact(length)
                if kind == 0x01:
                    self.received.append(json.loads(payload.decode()))
                elif kind == 0x02:
                    self.pcm += payload
        except Exception:
            pass

    def start(self):
        self.send_json({"t": "hello", "token": TOKEN, "device": "test-phone", "sdk": 34})
        self._reader.start()

    def send_json(self, obj):
        payload = json.dumps(obj).encode()
        self.sock.sendall(struct.pack(">BI", 0x01, len(payload)) + payload)

    def send_pcm(self, data):
        self.sock.sendall(struct.pack(">BI", 0x02, len(data)) + data)

    def wait_for(self, t, timeout=5.0):
        end = time.time() + timeout
        while time.time() < end:
            for msg in self.received:
                if msg.get("t") == t:
                    return msg
            time.sleep(0.02)
        return None

    def wait_for_call(self, t, call_id, timeout=5.0):
        end = time.time() + timeout
        while time.time() < end:
            for msg in self.received:
                if msg.get("t") == t and msg.get("call_id") == call_id:
                    return msg
            time.sleep(0.02)
        return None

    def wait_pcm(self, n, timeout=5.0):
        end = time.time() + timeout
        while time.time() < end:
            if len(self.pcm) >= n:
                return bytes(self.pcm[:n])
            time.sleep(0.02)
        return bytes(self.pcm)

    def close(self):
        # shutdown first: close() alone is deferred while the reader
        # thread is blocked in recv, so the server would not see the
        # disconnect until the socket timeout (5 s) fires.
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except Exception:
            pass
        try:
            self.sock.close()
        except Exception:
            pass


class ServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Short ring timeout so stale-ring expiry is testable in seconds.
        # Standard reply pack fixture: distinctive non-tone PCM for
        # the allowed reply, so tests can prove pack audio is played.
        import tempfile
        cls.replies_dir = tempfile.mkdtemp(prefix="coco-replies-")
        cls.pack_pcm = bytes((i * 53) % 241 for i in range(640 * 3))
        with open(os.path.join(cls.replies_dir, "allowed.pcm"), "wb") as f:
            f.write(cls.pack_pcm)
        with open(os.path.join(cls.replies_dir, "manifest.json"), "w") as f:
            json.dump({"replies": {"allowed": {
                "text": "Done, noted as allowed for that one action only.",
                "file": "allowed.pcm"}}}, f)
        env = dict(os.environ, COCO_VOICE_TOKEN=TOKEN,
                   COCO_VOICE_RING_TIMEOUT_SECONDS="2",
                   COCO_VOICE_PAIRING_FAILURE_DELAY_SECONDS="0",
                   COCO_VOICE_REPLIES_DIR=cls.replies_dir)
        cls.proc = subprocess.Popen(
            [sys.executable, SERVER, "--host", "127.0.0.1", "--port", str(HTTP_PORT),
             "--allow-test-inject"],
            env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        for _ in range(50):
            try:
                status, _ = http("GET", "/health")
                if status == 200:
                    break
            except Exception:
                time.sleep(0.1)
        else:
            raise RuntimeError("server did not start")

    @classmethod
    def tearDownClass(cls):
        cls.proc.terminate()
        try:
            cls.proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            cls.proc.kill()

    def test_health_needs_auth(self):
        status, body = http("GET", "/health", token="wrong")
        self.assertEqual(status, 401)
        status, body = http("GET", "/health")
        self.assertEqual(status, 200)
        self.assertEqual(body["service"], "coco-voice-server")
        self.assertEqual(body["stt"], "null (not installed)")
        self.assertEqual(body["tts"], "null (not installed)")

    def test_trigger_validation(self):
        status, body = http("POST", "/call/trigger", {"source": "x"})
        self.assertEqual(status, 400)

    def test_full_call_flow_with_voice_allow(self):
        phone = Phone()
        phone.start()
        self.assertIsNotNone(phone.wait_for("hello_ok"))

        status, body = http("POST", "/call/trigger", {
            "text": "Your GAIL order filled at 196 rupees.",
            "source": "stocks_buy", "tier": 2, "action_id": "act-1"})
        self.assertEqual(status, 202)
        call_id = body["call_id"]

        ring = phone.wait_for("ring")
        self.assertIsNotNone(ring)
        self.assertEqual(ring["call_id"], call_id)
        self.assertEqual(ring["tier"], 2)

        # Second trigger while ringing -> BUSY, never a second ring.
        status, _ = http("POST", "/call/trigger", {"text": "another", "source": "x"})
        self.assertEqual(status, 409)

        phone.send_json({"t": "answer", "call_id": call_id})
        self.assertIsNotNone(phone.wait_for("call_started"))
        speaking = phone.wait_for("speaking")
        self.assertIsNotNone(speaking)
        self.assertIn("GAIL", speaking["text"])

        # Pollar says allow -> voice_allow for exactly that one action.
        phone.send_json({"t": "inject_transcript", "text": "allow"})
        allow = phone.wait_for("voice_allow")
        self.assertIsNotNone(allow)
        self.assertEqual(allow["action_id"], "act-1")

        status, body = http("GET", f"/call/{call_id}")
        self.assertEqual(status, 200)
        self.assertEqual(body["call"]["voice_allow"]["action_id"], "act-1")
        self.assertIn("allow", body["call"]["transcript"])

        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        self.assertIsNotNone(phone.wait_for("end"))
        phone.close()

    def test_trigger_with_prerendered_audio_plays_exact_pcm(self):
        phone = Phone(); phone.start()
        self.assertIsNotNone(phone.wait_for("hello_ok"))
        # Distinctive non-tone pattern, exact frame multiple.
        pcm = bytes((i * 37) % 251 for i in range(640 * 3))
        status, body = http("POST", "/call/trigger", {
            "text": "Urgent test in my real voice.", "source": "test",
            "audio_pcm_b64": base64.b64encode(pcm).decode()})
        self.assertEqual(status, 202)
        call_id = body["call_id"]
        self.assertIsNotNone(phone.wait_for_call("ring", call_id))
        phone.send_json({"t": "answer", "call_id": call_id})
        self.assertIsNotNone(phone.wait_for("call_started"))
        self.assertIsNotNone(phone.wait_for("speaking"))
        self.assertEqual(phone.wait_pcm(len(pcm)), pcm)
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        self.assertIsNotNone(phone.wait_for("end"))
        phone.close()

    def test_trigger_without_audio_tone_fallback(self):
        phone = Phone(); phone.start()
        self.assertIsNotNone(phone.wait_for("hello_ok"))
        status, body = http("POST", "/call/trigger",
                            {"text": "Tone fallback test.", "source": "test"})
        self.assertEqual(status, 202)
        call_id = body["call_id"]
        self.assertIsNotNone(phone.wait_for_call("ring", call_id))
        phone.send_json({"t": "answer", "call_id": call_id})
        self.assertIsNotNone(phone.wait_for("call_started"))
        got = phone.wait_pcm(640)
        self.assertGreaterEqual(len(got), 640)  # NullTts tone frames
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        phone.close()

    def test_trigger_audio_validation_and_auth(self):
        oversize = base64.b64encode(b"\x00" * (16000 * 2 * 15 + 2)).decode()
        status, body = http("POST", "/call/trigger", {
            "text": "too long", "audio_pcm_b64": oversize})
        self.assertEqual(status, 413)
        self.assertEqual(body["error"]["code"], "AUDIO_TOO_LARGE")
        status, _ = http("POST", "/call/trigger", {
            "text": "bad b64", "audio_pcm_b64": "!!!not-base64!!!"})
        self.assertEqual(status, 400)
        status, _ = http("POST", "/call/trigger", {
            "text": "no auth",
            "audio_pcm_b64": base64.b64encode(b"\x00\x00" * 320).decode()},
            token=None)
        self.assertEqual(status, 401)

    def test_decline_and_missed(self):
        phone = Phone()
        phone.start()
        self.assertIsNotNone(phone.wait_for("hello_ok"))
        status, body = http("POST", "/call/trigger", {"text": "Test update", "source": "test"})
        call_id = body["call_id"]
        self.assertIsNotNone(phone.wait_for("ring"))
        phone.send_json({"t": "decline", "call_id": call_id, "reason": "busy"})
        end = phone.wait_for("end")
        self.assertIsNotNone(end)
        self.assertEqual(end["reason"], "declined")
        status, body = http("GET", f"/call/{call_id}")
        self.assertEqual(body["call"]["state"], "declined")
        phone.close()

    def test_push_to_talk_flow(self):
        phone = Phone()
        phone.start()
        self.assertIsNotNone(phone.wait_for("hello_ok"))
        phone.send_json({"t": "talk_start"})
        self.assertIsNotNone(phone.wait_for("call_started"))
        phone.send_json({"t": "inject_transcript", "text": "what is my BTC level"})
        speaking = phone.wait_for("speaking")
        self.assertIsNotNone(speaking)
        phone.send_json({"t": "end", "call_id": "x", "reason": "done"})
        phone.close()

    def test_tier3_allow_needs_pin(self):
        phone = Phone()
        phone.start()
        self.assertIsNotNone(phone.wait_for("hello_ok"))
        status, body = http("POST", "/call/trigger", {
            "text": "Confirm the payment?", "source": "test",
            "tier": 3, "action_id": "pay-1"})
        call_id = body["call_id"]
        self.assertIsNotNone(phone.wait_for("ring"))
        phone.send_json({"t": "answer", "call_id": call_id})
        self.assertIsNotNone(phone.wait_for("call_started"))
        phone.wait_for("speaking")
        phone.send_json({"t": "inject_transcript", "text": "allow"})
        allow = phone.wait_for("voice_allow")
        self.assertIsNotNone(allow)
        status, body = http("GET", f"/call/{call_id}")
        self.assertTrue(body["call"]["voice_allow"]["needs_pin"])
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        phone.close()

    def _answered_call(self, tier=2, action_id="act-talk"):
        phone = Phone(); phone.start()
        self.assertIsNotNone(phone.wait_for("hello_ok"))
        status, body = http("POST", "/call/trigger", {
            "text": "Urgent: approve this?", "source": "test",
            "tier": tier, "action_id": action_id})
        self.assertEqual(status, 202)
        call_id = body["call_id"]
        self.assertIsNotNone(phone.wait_for_call("ring", call_id))
        phone.send_json({"t": "answer", "call_id": call_id})
        self.assertIsNotNone(phone.wait_for_call("call_started", call_id))
        self.assertIsNotNone(phone.wait_for("speaking"))
        self.assertIsNotNone(phone.wait_for("speaking_end"))
        return phone, call_id

    def test_talkback_transcript_allow_tier2(self):
        phone, call_id = self._answered_call(tier=2)
        phone.send_json({"t": "transcript", "call_id": call_id,
                         "text": "allow", "language": "en-IN", "final": True})
        allow = phone.wait_for("voice_allow")
        self.assertIsNotNone(allow)
        self.assertEqual(allow["action_id"], "act-talk")
        status, body = http("GET", f"/call/{call_id}")
        self.assertIn("allow", body["call"]["transcript"])
        self.assertEqual(body["call"]["voice_allow"]["tier"], 2)
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        phone.close()

    def test_talkback_transcript_deny_and_hindi_allow(self):
        phone, call_id = self._answered_call(tier=2)
        phone.send_json({"t": "transcript", "call_id": call_id,
                         "text": "nahi", "language": "hi-IN", "final": True})
        # Deny reply is spoken (text + tone) and recorded, no voice_allow.
        deadline = time.time() + 5
        while time.time() < deadline:
            texts = [m.get("text", "") for m in phone.received
                     if m.get("t") == "speaking"]
            if any("cancelled" in t for t in texts):
                break
            time.sleep(0.02)
        else:
            self.fail("deny reply not spoken")
        self.assertIsNone(phone.wait_for("voice_allow", timeout=0.5))
        status, body = http("GET", f"/call/{call_id}")
        self.assertIn("nahi", body["call"]["transcript"])
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        phone.close()

    def test_talkback_transcript_tier3_needs_pin(self):
        phone, call_id = self._answered_call(tier=3, action_id="pay-talk")
        phone.send_json({"t": "transcript", "call_id": call_id,
                         "text": "haan", "language": "hi-IN", "final": True})
        allow = phone.wait_for("voice_allow")
        self.assertIsNotNone(allow)
        status, body = http("GET", f"/call/{call_id}")
        self.assertTrue(body["call"]["voice_allow"]["needs_pin"])
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        phone.close()

    def test_talkback_transcript_wrong_call_rejected(self):
        phone, call_id = self._answered_call(tier=2)
        phone.send_json({"t": "transcript", "call_id": "wrong-call",
                         "text": "allow", "language": "en-IN", "final": True})
        err = phone.wait_for("error")
        self.assertIsNotNone(err)
        self.assertEqual(err["code"], "TRANSCRIPT_REJECTED")
        status, body = http("GET", f"/call/{call_id}")
        self.assertEqual(body["call"]["transcript"], [])
        self.assertIsNone(body["call"]["voice_allow"])
        # Partial transcripts are rejected too; only finals act.
        phone.send_json({"t": "transcript", "call_id": call_id,
                         "text": "allow", "final": False})
        time.sleep(0.3)
        status, body = http("GET", f"/call/{call_id}")
        self.assertEqual(body["call"]["transcript"], [])
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        phone.close()

    def test_reply_pack_plays_coco_voice_not_tone(self):
        phone, call_id = self._answered_call(tier=2)
        time.sleep(0.3)   # trigger tone fully received
        offset = len(phone.pcm)
        phone.send_json({"t": "transcript", "call_id": call_id,
                         "text": "allow", "language": "en-IN", "final": True})
        self.assertIsNotNone(phone.wait_for("voice_allow"))
        deadline = time.time() + 5
        while time.time() < deadline and \
                bytes(phone.pcm[offset:offset + len(self.pack_pcm)]) != self.pack_pcm:
            time.sleep(0.02)
        self.assertEqual(
            bytes(phone.pcm[offset:offset + len(self.pack_pcm)]),
            self.pack_pcm)
        status, body = http("GET", "/health")
        self.assertEqual(body["reply_pack"], 1)
        status, body = http("GET", f"/call/{call_id}")
        self.assertIn("Done, noted as allowed for that one action only.",
                      body["call"]["replies"])
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        phone.close()

    def test_missing_pack_entry_falls_back_to_tone(self):
        # "hello" reply has no pack entry in the fixture: tone plays,
        # speaking/speaking_end still arrive, reply is recorded.
        phone, call_id = self._answered_call(tier=2)
        time.sleep(0.3)
        offset = len(phone.pcm)
        before = len([m for m in phone.received
                      if m.get("t") == "speaking_end"])
        phone.send_json({"t": "transcript", "call_id": call_id,
                         "text": "hello coco", "language": "en-IN",
                         "final": True})
        deadline = time.time() + 5
        while time.time() < deadline:
            ends = len([m for m in phone.received
                        if m.get("t") == "speaking_end"])
            if ends > before and len(phone.pcm) > offset:
                break
            time.sleep(0.02)
        else:
            self.fail("fallback reply not spoken")
        self.assertNotEqual(
            bytes(phone.pcm[offset:offset + len(self.pack_pcm)]),
            self.pack_pcm)
        status, body = http("GET", f"/call/{call_id}")
        self.assertTrue(any("Hello Pollar" in r
                            for r in body["call"]["replies"]))
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        phone.close()

    def test_speak_endpoint_pushes_freeform_reply(self):
        phone, call_id = self._answered_call(tier=2)
        pcm = bytes((i * 29) % 239 for i in range(640 * 2))
        # Auth, validation, oversize.
        status, _ = http("POST", f"/call/{call_id}/speak",
                         {"text": "hi"}, token=None)
        self.assertEqual(status, 401)
        status, _ = http("POST", f"/call/{call_id}/speak", {"text": ""})
        self.assertEqual(status, 400)
        status, _ = http("POST", f"/call/{call_id}/speak",
                         {"text": "hi", "audio_pcm_b64": "!!!bad!!!"})
        self.assertEqual(status, 400)
        oversize = base64.b64encode(b"\x00" * (16000 * 2 * 15 + 2)).decode()
        status, body = http("POST", f"/call/{call_id}/speak",
                            {"text": "hi", "audio_pcm_b64": oversize})
        self.assertEqual(status, 413)
        self.assertEqual(body["error"]["code"], "AUDIO_TOO_LARGE")
        status, _ = http("POST", "/call/deadbeef0000/speak",
                         {"text": "hi"})
        self.assertEqual(status, 404)
        # Active push via the "active" alias plays exact PCM.
        time.sleep(0.3)
        offset = len(phone.pcm)
        status, body = http("POST", "/call/active/speak", {
            "text": "Yes Pollar, I can hear you clearly.",
            "audio_pcm_b64": base64.b64encode(pcm).decode()})
        self.assertEqual(status, 200)
        self.assertEqual(body["source"], "pushed")
        self.assertEqual(body["call_id"], call_id)
        deadline = time.time() + 5
        while time.time() < deadline and \
                bytes(phone.pcm[offset:offset + len(pcm)]) != pcm:
            time.sleep(0.02)
        self.assertEqual(bytes(phone.pcm[offset:offset + len(pcm)]), pcm)
        texts = [m.get("text", "") for m in phone.received
                 if m.get("t") == "speaking"]
        self.assertIn("Yes Pollar, I can hear you clearly.", texts)
        status, body = http("GET", f"/call/{call_id}")
        self.assertIn("Yes Pollar, I can hear you clearly.",
                      body["call"]["replies"])
        # Ended call rejects the push.
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        self.assertIsNotNone(phone.wait_for_call("end", call_id))
        time.sleep(0.3)
        status, body = http("POST", f"/call/{call_id}/speak",
                            {"text": "too late"})
        self.assertEqual(status, 409)
        self.assertEqual(body["error"]["code"], "NOT_ACTIVE")
        phone.close()

    def test_reply_pack_loader_missing_and_invalid(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("coco_server", SERVER)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        self.assertEqual(mod.load_reply_pack("/nonexistent-dir-xyz"), 0)
        self.assertEqual(mod.REPLY_PACK_BY_KEY, {})
        import tempfile
        d = tempfile.mkdtemp(prefix="coco-replies-bad-")
        with open(os.path.join(d, "ok.pcm"), "wb") as f:
            f.write(b"\x01\x00" * 320)
        with open(os.path.join(d, "manifest.json"), "w") as f:
            json.dump({"replies": {
                "ok": {"text": "Okay.", "file": "ok.pcm"},
                "missing": {"text": "Gone.", "file": "nope.pcm"},
                "escape": {"text": "Escape.", "file": "../server.py"},
                "junk": "not-a-dict"}}, f)
        # ../server.py basename-resolves inside the pack dir, where it
        # does not exist, so only the valid entry loads.
        self.assertEqual(mod.load_reply_pack(d), 1)
        self.assertIn("ok", mod.REPLY_PACK_BY_KEY)
        self.assertIn("Okay.", mod.REPLY_PACK_BY_TEXT)

    def test_client_error_logged_not_fatal(self):
        phone, call_id = self._answered_call(tier=2)
        phone.send_json({"t": "client_error", "code": "recognizer_error_7<script>"})
        time.sleep(0.3)
        # Call untouched and still usable afterwards.
        status, body = http("GET", f"/call/{call_id}")
        self.assertEqual(body["call"]["state"], "active")
        self.assertEqual(body["call"]["transcript"], [])
        phone.send_json({"t": "transcript", "call_id": call_id,
                         "text": "allow", "language": "en-IN", "final": True})
        allow = phone.wait_for("voice_allow")
        self.assertIsNotNone(allow)
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        phone.close()

    def wait_no_phone(self, timeout=5.0):
        end = time.time() + timeout
        while time.time() < end:
            status, body = http("GET", "/health")
            if status == 200 and not body.get("phone_connected"):
                return True
            time.sleep(0.05)
        return False

    def test_queued_ring_delivered_while_fresh(self):
        self.assertTrue(self.wait_no_phone())
        status, body = http("POST", "/call/trigger",
                            {"text": "Queued update", "source": "test"})
        self.assertEqual(status, 202)
        self.assertEqual(body["state"], "queued")
        call_id = body["call_id"]
        phone = Phone()
        phone.start()
        self.assertIsNotNone(phone.wait_for("hello_ok"))
        ring = phone.wait_for_call("ring", call_id)
        self.assertIsNotNone(ring)
        phone.send_json({"t": "decline", "call_id": call_id, "reason": "busy"})
        self.assertIsNotNone(phone.wait_for_call("end", call_id))
        phone.close()

    def test_session_reuse_after_end_second_ring_same_connection(self):
        phone = Phone()
        phone.start()
        self.assertIsNotNone(phone.wait_for("hello_ok"))
        for text in ("First update", "Second update"):
            status, body = http("POST", "/call/trigger",
                                {"text": text, "source": "test"})
            self.assertEqual(status, 202)
            call_id = body["call_id"]
            self.assertIsNotNone(phone.wait_for_call("ring", call_id))
            phone.send_json({"t": "answer", "call_id": call_id})
            self.assertIsNotNone(phone.wait_for_call("call_started", call_id))
            phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
            self.assertIsNotNone(phone.wait_for_call("end", call_id))
            # Android echoes the server "end" back; that must be a no-op,
            # not a disconnect and not an end-bounce loop.
            phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
            status, body = http("GET", f"/call/{call_id}")
            self.assertEqual(body["call"]["state"], "ended")
        # Still the same socket: health shows the phone connected and no
        # second hello was ever sent.
        status, body = http("GET", "/health")
        self.assertTrue(body["phone_connected"])
        phone.close()

    def test_stale_ring_expires_and_never_rings_on_reconnect(self):
        self.assertTrue(self.wait_no_phone())
        status, body = http("POST", "/call/trigger",
                            {"text": "Stale update", "source": "test"})
        self.assertEqual(status, 202)
        self.assertEqual(body["state"], "queued")
        call_id = body["call_id"]
        # Past the 2 s test ring timeout, with no phone ever connecting:
        # the record must already be missed (timer expiry, not lazy).
        time.sleep(2.6)
        status, body = http("GET", f"/call/{call_id}")
        self.assertEqual(body["call"]["state"], "missed")
        self.assertEqual(body["call"]["end_reason"], "missed")
        # Phone connects late: no stale ring may be pushed.
        phone = Phone()
        phone.start()
        self.assertIsNotNone(phone.wait_for("hello_ok"))
        time.sleep(0.8)
        self.assertIsNone(phone.wait_for_call("ring", call_id, timeout=0.1))
        # And a fresh trigger on that connection rings normally (the
        # stale ring does not block it as BUSY).
        status, body = http("POST", "/call/trigger",
                            {"text": "Fresh update", "source": "test"})
        self.assertEqual(status, 202)
        fresh_id = body["call_id"]
        self.assertIsNotNone(phone.wait_for_call("ring", fresh_id))
        phone.send_json({"t": "decline", "call_id": fresh_id, "reason": "busy"})
        self.assertIsNotNone(phone.wait_for_call("end", fresh_id))
        phone.close()

    # --- Pairing-code provisioning -------------------------------------

    def mint_code(self):
        status, body = http("POST", "/pair/code", {})
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"])
        self.assertRegex(body["code"], r"^[0-9]{6}$")
        return body

    @staticmethod
    def wrong_code(code):
        return f"{(int(code) + 1) % 1_000_000:06d}"

    def assert_pairing_failed(self, status, body):
        self.assertEqual(status, 401)
        self.assertEqual(body, {"ok": False,
                                "error": {"code": "PAIRING_FAILED"}})

    def test_pairing_success_returns_token_host_port_and_reuse_fails(self):
        minted = self.mint_code()
        self.assertEqual(minted["expires_in_seconds"], 900)
        self.assertAlmostEqual(minted["expires_at"], time.time() + 900, delta=10)
        # No Authorization header: the code alone is the credential.
        status, body = http("POST", "/pair", {"code": minted["code"]}, token=None)
        self.assertEqual(status, 200)
        self.assertEqual(body, {"ok": True, "token": TOKEN,
                                "host": "127.0.0.1", "port": HTTP_PORT})
        # Single-use: the same code never works twice.
        status, body = http("POST", "/pair", {"code": minted["code"]}, token=None)
        self.assert_pairing_failed(status, body)

    def test_pairing_wrong_code_fails_generic(self):
        minted = self.mint_code()
        status, body = http("POST", "/pair",
                            {"code": self.wrong_code(minted["code"])}, token=None)
        self.assert_pairing_failed(status, body)
        # Malformed codes get the identical generic failure, no oracle.
        for bad in ("12345", "abcdef", "", 123456, None):
            status, body = http("POST", "/pair", {"code": bad}, token=None)
            self.assert_pairing_failed(status, body)
        # That reached the 5-failure limit, so the real code is invalidated.
        status, body = http("POST", "/pair", {"code": minted["code"]}, token=None)
        self.assert_pairing_failed(status, body)

    def test_pairing_rate_limit_five_wrong_attempts_invalidates(self):
        minted = self.mint_code()
        wrong = self.wrong_code(minted["code"])
        for _ in range(4):
            status, body = http("POST", "/pair", {"code": wrong}, token=None)
            self.assert_pairing_failed(status, body)
        # Still alive after 4 failures: the right code redeems.
        status, body = http("POST", "/pair", {"code": minted["code"]}, token=None)
        self.assertEqual(status, 200)
        # A fresh code burned by all 5 attempts is invalidated.
        minted = self.mint_code()
        wrong = self.wrong_code(minted["code"])
        for _ in range(5):
            status, body = http("POST", "/pair", {"code": wrong}, token=None)
            self.assert_pairing_failed(status, body)
        status, body = http("POST", "/pair", {"code": minted["code"]}, token=None)
        self.assert_pairing_failed(status, body)

    def test_pairing_new_code_invalidates_old(self):
        first = self.mint_code()["code"]
        second = self.mint_code()["code"]
        while second == first:   # 1-in-a-million collision: mint again
            second = self.mint_code()["code"]
        status, body = http("POST", "/pair", {"code": first}, token=None)
        self.assert_pairing_failed(status, body)
        status, body = http("POST", "/pair", {"code": second}, token=None)
        self.assertEqual(status, 200)
        self.assertEqual(body["token"], TOKEN)

    def test_pairing_auth_boundaries(self):
        minted = self.mint_code()
        # /pair/code needs the Bearer token; no header and wrong token fail.
        status, body = http("POST", "/pair/code", {}, token=None)
        self.assertEqual(status, 401)
        self.assertEqual(body["error"]["code"], "UNAUTHENTICATED")
        status, _ = http("POST", "/pair/code", {}, token="wrong")
        self.assertEqual(status, 401)
        # /pair is the only unauthenticated route: trigger/health still 401.
        status, _ = http("POST", "/call/trigger",
                         {"text": "hi", "source": "test"}, token=None)
        self.assertEqual(status, 401)
        status, _ = http("GET", "/health", token=None)
        self.assertEqual(status, 401)
        # The unauthenticated /pair/code attempts neither minted nor
        # invalidated a code: the original still redeems.
        status, body = http("POST", "/pair", {"code": minted["code"]}, token=None)
        self.assertEqual(status, 200)

    def test_pair_code_script_prints_only_code_and_expiry(self):
        env = dict(os.environ, COCO_VOICE_TOKEN=TOKEN,
                   COCO_VOICE_HOST="127.0.0.1", COCO_VOICE_PORT=str(HTTP_PORT))
        out = subprocess.run(
            [sys.executable, os.path.join(HERE, "pair_code.py")],
            env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual(out.returncode, 0, out.stderr)
        self.assertNotIn(TOKEN, out.stdout)
        self.assertIn("IST", out.stdout)
        import re
        m = re.search(r"Pairing code: ([0-9]{6})", out.stdout)
        self.assertIsNotNone(m, out.stdout)
        status, body = http("POST", "/pair", {"code": m.group(1)}, token=None)
        self.assertEqual(status, 200)
        self.assertEqual(body["token"], TOKEN)

    def test_pairing_manager_expiry_and_storage(self):
        import hashlib
        import importlib.util
        spec = importlib.util.spec_from_file_location("coco_server", SERVER)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)

        manager = mod.PairingManager()
        # No active code: generic failure, same as a wrong code.
        self.assertFalse(manager.redeem("123456", TOKEN))
        code, expires_at = manager.generate(TOKEN, ttl_seconds=10, now=1000.0)
        self.assertEqual(expires_at, 1010.0)
        # Only a salted HMAC is stored, never the plaintext code.
        self.assertEqual(len(manager._digest), 32)
        self.assertNotEqual(manager._digest,
                            hashlib.sha256(code.encode()).digest())
        # Expired: fails even with the right code, and stays dead.
        self.assertFalse(manager.redeem(code, TOKEN, now=1010.0))
        self.assertFalse(manager.redeem(code, TOKEN, now=1005.0))
        # Inside the lifetime the right code works exactly once.
        code, _ = manager.generate(TOKEN, ttl_seconds=10, now=2000.0)
        self.assertTrue(manager.redeem(code, TOKEN, now=2009.0))
        self.assertFalse(manager.redeem(code, TOKEN, now=2009.0))

    def test_approval_synonyms_and_negation(self):
        # Showcase 2026-12-13: "approve" / "I am approving it allow"
        # recorded no voice_allow. Synonyms allow, negation denies.
        import importlib.util
        spec = importlib.util.spec_from_file_location("coco_server", SERVER)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        for text in ("approve", "I approve it", "approved", "go ahead",
                     "I am approving it allow", "yes approve", "proceed",
                     "haan manzoor hai", "allow"):
            self.assertTrue(mod.is_allow(text), text)
            self.assertFalse(mod.is_deny(text), text)
        for text in ("do not approve", "not approved", "no cancel"):
            self.assertFalse(mod.is_allow(text), text)
            self.assertTrue(mod.is_deny(text), text)
        self.assertFalse(mod.is_allow("nothing thank you"))
        self.assertFalse(mod.is_deny("nothing thank you"))

    def test_talkback_transcript_approve_records_voice_allow(self):
        phone, call_id = self._answered_call(tier=2)
        phone.send_json({"t": "transcript", "call_id": call_id,
                         "text": "approve", "language": "en-IN",
                         "final": True})
        allow = phone.wait_for("voice_allow")
        self.assertIsNotNone(allow)
        status, body = http("GET", f"/call/{call_id}")
        self.assertEqual(body["call"]["voice_allow"]["tier"], 2)
        self.assertEqual(body["call"]["voice_allow"]["transcript"],
                         "approve")
        self.assertIn("Done, noted as allowed for that one action only.",
                      body["call"]["replies"])
        phone.send_json({"t": "end", "call_id": call_id, "reason": "done"})
        phone.close()

    def test_reply_truncation(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("coco_server", SERVER)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        long = "word " * 60
        self.assertLessEqual(len(mod.truncate_reply(long).split()), 26)
        self.assertTrue(mod.truncate_reply(long).endswith("."))
        self.assertEqual(mod.truncate_reply("short reply"), "short reply")


class TokenlessDevServerTest(unittest.TestCase):
    """Loopback dev mode with no token configured: existing routes keep
    their tokenless behaviour, but pairing must not hand out an empty
    token, so /pair/code is 503 and /pair is the generic 401."""

    PORT = HTTP_PORT + 10

    @classmethod
    def setUpClass(cls):
        env = dict(os.environ, COCO_VOICE_TOKEN="",
                   COCO_VOICE_PAIRING_FAILURE_DELAY_SECONDS="0")
        cls.proc = subprocess.Popen(
            [sys.executable, SERVER, "--host", "127.0.0.1",
             "--port", str(cls.PORT)],
            env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        for _ in range(50):
            try:
                status, _ = http("GET", "/health", token=None, port=cls.PORT)
                if status == 200:
                    break
            except Exception:
                time.sleep(0.1)
        else:
            raise RuntimeError("tokenless server did not start")

    @classmethod
    def tearDownClass(cls):
        cls.proc.terminate()
        try:
            cls.proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            cls.proc.kill()

    def test_pairing_unavailable_without_token(self):
        # Dev behaviour preserved: health answers without a token.
        status, _ = http("GET", "/health", token=None, port=self.PORT)
        self.assertEqual(status, 200)
        status, body = http("POST", "/pair/code", {}, token=None, port=self.PORT)
        self.assertEqual(status, 503)
        self.assertEqual(body, {"ok": False,
                                "error": {"code": "PAIRING_UNAVAILABLE"}})
        status, body = http("POST", "/pair", {"code": "123456"},
                            token=None, port=self.PORT)
        self.assertEqual(status, 401)
        self.assertEqual(body, {"ok": False,
                                "error": {"code": "PAIRING_FAILED"}})


if __name__ == "__main__":
    unittest.main(verbosity=2)
