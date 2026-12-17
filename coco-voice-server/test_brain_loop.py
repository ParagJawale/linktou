#!/usr/bin/env python3
"""Unit tests for brain_loop with fake call data. No live ring, no
fake-phone against the deployed server, no network (BTC fetcher is
injected; LLM env is cleared)."""
import os
import tempfile
import unittest
from datetime import datetime
from pathlib import Path

os.environ.pop("OPENROUTER_API_KEY", None)

import brain_loop
from brain_loop import BrainLoop, GENERIC_REPLY, template_reply

GENERIC = GENERIC_REPLY
ALLOWED = "Done, noted as allowed for that one action only."
HELLO = "Hello Pollar, I can hear you. Tell me what you need."


def call(transcript, replies, state="active", call_id="testcall1234"):
    return {"call_id": call_id, "state": state,
            "transcript": transcript, "replies": replies}


class LoopTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.kill = Path(self.tmp.name) / "BRAIN_LOOP_OFF"
        self.spoken = []
        self.loop = BrainLoop(
            speak_fn=lambda cid, text, lang: self.spoken.append(
                (cid, text, lang)) or True,
            kill_switch=self.kill,
            log_path=Path(self.tmp.name) / "log.jsonl")

    def tearDown(self):
        self.tmp.cleanup()

    def test_generic_turn_gets_brain_reply(self):
        d = self.loop.handle_calls([call(
            ["what time is it"], [GENERIC])])
        self.assertEqual(d[0]["decision"], "replied")
        self.assertIn("India", self.spoken[0][1])

    def test_standard_pack_turns_ignored(self):
        d = self.loop.handle_calls([call(
            ["allow", "hello"], [ALLOWED, HELLO])])
        self.assertEqual([x["decision"] for x in d],
                         ["skip_standard_pack"] * 2)
        self.assertEqual(self.spoken, [])

    def test_dedupe_same_snapshot_twice(self):
        snap = [call(["how are you"], [GENERIC])]
        self.loop.handle_calls(snap)
        self.loop.handle_calls(snap)
        self.assertEqual(len(self.spoken), 1)

    def test_only_active_calls(self):
        d = self.loop.handle_calls([call(
            ["how are you"], [GENERIC], state="ended")])
        self.assertEqual(d, [])
        self.assertEqual(self.spoken, [])

    def test_kill_switch_blocks(self):
        self.kill.touch()
        d = self.loop.handle_calls([call(["how are you"], [GENERIC])])
        self.assertEqual(d[0]["decision"], "skip_kill_switch")
        self.assertEqual(self.spoken, [])

    def test_cap_six_per_call(self):
        turns = [f"question number {i} about stuff" for i in range(9)]
        d = self.loop.handle_calls([call(turns, [GENERIC] * 9)])
        decisions = [x["decision"] for x in d]
        self.assertEqual(decisions.count("replied"), 6)
        self.assertEqual(decisions.count("skip_cap"), 3)
        self.assertEqual(len(self.spoken), 6)

    def test_unaligned_reply_waits(self):
        d = self.loop.handle_calls([call(["how are you"], [])])
        self.assertEqual(d, [])
        d = self.loop.handle_calls([call(["how are you"], [GENERIC])])
        self.assertEqual(d[0]["decision"], "replied")

    def test_action_request_refused_no_action(self):
        d = self.loop.handle_calls([call(
            ["send a whatsapp message to Shraddha"], [GENERIC])])
        self.assertEqual(d[0]["decision"], "replied")
        self.assertIn("only answer", self.spoken[0][1])
        self.assertIn("in chat", self.spoken[0][1])


class TemplateTest(unittest.TestCase):
    def test_btc_price_injected(self):
        reply, lang = template_reply(
            "what is the bitcoin price", btc_fetcher=lambda: 48086.1)
        self.assertIn("48,086", reply)
        self.assertEqual(lang, "en")

    def test_btc_fetch_failure_honest(self):
        reply, _ = template_reply("bitcoin price",
                                  btc_fetcher=lambda: None)
        self.assertIn("could not fetch", reply)

    def test_time_ist(self):
        now = datetime(2026, 12, 12, 20, 30, tzinfo=brain_loop.IST)
        reply, _ = template_reply("what time is it", now=now)
        self.assertIn("8:30 PM", reply)

    def test_hindi_feminine(self):
        reply, lang = template_reply("kya haal hai, batao")
        self.assertEqual(lang, "hi")
        self.assertTrue(any(w in reply for w in
                            ("sakti", "bhejti", "gayi", "hoon")))

    def test_hindi_action_refusal_feminine(self):
        reply, lang = template_reply("ye message bhej do")
        self.assertEqual(lang, "hi")
        self.assertIn("sakti hoon", reply)

    def test_echo_specific(self):
        reply, _ = template_reply(
            "how is the progress for the model training")
        self.assertTrue("model" in reply or "training" in reply
                        or "chat" in reply)

    def test_no_em_dash_anywhere(self):
        for text in ("how are you", "send money", "random question",
                     "kya hai ye"):
            reply, _ = template_reply(text)
            self.assertNotIn("\u2014", reply)
            self.assertLessEqual(len(reply.split()), 25)


class LiveContextTest(unittest.TestCase):
    def test_thank_you_anytime(self):
        reply, lang, src = brain_loop.compose_reply("nothing thank you")
        self.assertEqual(reply, "Anytime.")

    def test_work_context_bounded(self):
        ctx = brain_loop.work_context()
        self.assertLessEqual(len(ctx), 800)


if __name__ == "__main__":
    unittest.main()
