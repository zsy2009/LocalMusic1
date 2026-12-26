import json
import os
import tempfile
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import patch

import requests

import lyric_translation as tr


SOURCE = "\ufeff[ar:Test]\r\n[00:01.02][00:05]Blue box\r\n\r\n[00:02]中文\r\n[00:03]箱は空です"
LINES = {"1": "蓝盒子", "4": "盒子是空的"}


def completion(content, reason="stop", refusal=None):
    return {"choices": [{"finish_reason": reason, "message": {"content": content, "refusal": refusal}}]}


class TranslationTests(unittest.TestCase):
    def setUp(self):
        directory = self.enterContext(tempfile.TemporaryDirectory())
        self.enterContext(patch.object(tr, "CACHE", Path(directory) / "test.sqlite"))
        self.enterContext(patch.dict(os.environ, DEEPSEEK_API_KEY="mock"))
        self.post = self.enterContext(patch.object(requests, "post"))
        self.post.return_value.json.return_value = completion(json.dumps({"lines": LINES}))

    def test_language_and_original_rows(self):
        self.assertEqual(tr.source_rows(SOURCE), {"1": "Blue box", "4": "箱は空です"})
        self.assertEqual(tr.source_rows("中文\n\n안녕\nHola\nПривет"), {"2": "안녕", "3": "Hola", "4": "Привет"})
        for text in (None, "", "[ar:Test]\n[00:01]作词 : Test\n[00:02]這是中文\n[00:03]123！", "[00:01]纯音乐，请欣赏"):
            self.assertFalse(tr.translation_info(text))
        self.post.assert_not_called()

    def test_cache_survives_reopen_and_ignores_outdated_requests(self):
        meta = tr.translation_info(SOURCE)
        revision = meta["translation_id"]
        self.assertIsNone(meta["translations"])
        for stale in (SOURCE + "!", "中文", None):
            with self.assertRaises(tr.LyricsChanged):
                tr.translation_info(stale, revision)
        self.post.assert_not_called()
        result = tr.translation_info(SOURCE, revision)
        self.assertEqual(result["translations"], LINES)
        payload = self.post.call_args.kwargs["json"]
        self.assertEqual(json.loads(payload["messages"][1]["content"]), tr.source_rows(SOURCE))
        self.assertEqual(payload["response_format"], {"type": "json_object"})
        self.assertIsNone(tr.translation_info(SOURCE + "!")["translations"])
        del os.environ["DEEPSEEK_API_KEY"]
        self.assertEqual(tr.translation_info(SOURCE), result)
        self.assertEqual(tr.translation_info(SOURCE, revision), result)
        self.post.assert_called_once()

    def test_concurrent_requests_share_one_generation(self):
        revision = tr.translation_info(SOURCE)["translation_id"]

        def slow_response(*args, **kwargs):
            time.sleep(.1)
            return self.post.return_value

        self.post.side_effect = slow_response
        with ThreadPoolExecutor(max_workers=4) as pool:
            results = list(pool.map(lambda _: tr.translation_info(SOURCE, revision), range(4)))
        self.assertTrue(all(r["translations"] == LINES for r in results))
        self.post.assert_called_once()

    def test_apology_in_normal_lyrics_is_not_a_refusal(self):
        meta = tr.translation_info("Sorry")
        self.post.return_value.json.return_value = completion('{"lines":{"0":"对不起"}}')
        result = tr.translation_info("Sorry", meta["translation_id"])
        self.assertEqual(result["translations"], {"0": "对不起"})

    def test_failure_never_leaks_or_poisons_cache(self):
        revision = tr.translation_info(SOURCE)["translation_id"]
        valid = json.dumps({"lines": LINES})
        invalid = [
            completion(valid, "content_filter"), completion(valid, "length"),
            completion(valid, refusal="refused"), completion('{"refused":true}'),
            completion("I cannot translate this"), completion(""),
            completion('{"lines":{"1":"缺少一行"}}'),
            completion('{"lines":{"1":"抱歉，无法翻译","4":"盒子是空的"}}'),
            completion('{"lines":{"1":"蓝盒子","4":"untranslated"}}'),
        ]
        with self.assertLogs(level="WARNING"):
            for response in invalid:
                self.post.return_value.json.return_value = response
                self.assertFalse(tr.translation_info(SOURCE, revision))
                self.assertIsNone(tr.translation_info(SOURCE)["translations"])
            self.post.side_effect = requests.Timeout()
            self.assertFalse(tr.translation_info(SOURCE, revision))
        self.post.side_effect = None
        self.post.return_value.json.return_value = completion(valid)
        self.assertEqual(tr.translation_info(SOURCE, revision)["translations"], LINES)


if __name__ == "__main__":
    unittest.main()
