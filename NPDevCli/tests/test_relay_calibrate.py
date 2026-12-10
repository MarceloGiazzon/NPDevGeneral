"""`npdev ai relay calibrate`: a calibration run (answers + results.json) becomes the numbers in relay-targets.json.

Run with: python -m unittest NPDevCli.tests.test_relay_calibrate -v
"""
from __future__ import annotations

import argparse
import contextlib
import io
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))

import npdev_relay as relay_cli  # noqa: E402
import npdev_relay_calibrate as cal  # noqa: E402
import npdev_relay_targets as rt  # noqa: E402

FENCE = "`" * 3


def output_answer(test: str, lines: int | None = None, end: bool = True, prose: str = "") -> str:
    """What a chat that followed the o-test would send back, optionally stopping after `lines` lines."""
    n = cal.OUTPUT_TESTS[test] // cal.LINE_CHARS
    shown = n if lines is None else lines
    body = "\n".join(cal.line_text(i) for i in range(1, shown + 1))
    tail = f"\n{cal.END_WORD} L{n:04d}" if end and shown == n else ""
    return f"{FENCE}\n{body}\n{FENCE}{tail}{prose}\n" if shown == n else f"{FENCE}\n{body}"


def paste_answer(last_line: int) -> str:
    return f"ULTIMA=L{last_line:04d}"


def results_for(*targets, plan="free", model="Some model", chip=False) -> dict:
    return {"targets": {t: {"plan": plan, "modelShown": model, "pasteViaAttachmentChip": chip, "tests": {}} for t in targets}}


class TheTestsThemselvesTests(unittest.TestCase):
    def test_the_paste_prompt_matches_the_kit_the_owner_pastes(self):
        for name, (chars, last) in {"p40": (39901, "L0395"), "p80": (79901, "L0795")}.items():
            prompt, expected = cal.paste_prompt(cal.PASTE_TESTS[name])
            self.assertEqual((len(prompt), expected), (chars, last))
            self.assertTrue(prompt.endswith(f"(the last line above is {last})\n"))
            self.assertLessEqual(len(prompt), cal.PASTE_TESTS[name])

    def test_a_complete_output_answer_is_complete_and_a_cut_one_says_where(self):
        done = cal.analyze_output(output_answer("o06"), "o06")
        self.assertEqual((done["status"], done["goodLines"], done["endLine"]), ("COMPLETE", 60, True))
        cut = cal.analyze_output(output_answer("o12", lines=80), "o12")
        self.assertEqual((cut["status"], cut["goodLines"], cut["goodChars"]), ("CUT", 80, 8000))

    def test_an_answer_that_skips_or_elides_lines_deviates_at_the_first_bad_line(self):
        lines = [cal.line_text(i) for i in range(1, 61)]
        lines[29] = "... (30 more lines)"
        lines.append(cal.line_text(61))
        deviated = cal.analyze_output(f"{FENCE}\n" + "\n".join(lines) + f"\n{FENCE}", "o06")
        self.assertEqual((deviated["status"], deviated["goodLines"], deviated["firstBadLine"]), ("DEVIATED", 29, 30))

    def test_an_answer_with_no_lines_measures_nothing(self):
        self.assertEqual(cal.analyze_output("I cannot do that, sorry.", "o06")["status"], "EMPTY")

    def test_a_chat_that_asks_to_continue_is_flagged(self):
        run = cal.analyze_output(output_answer("o06", lines=50) + "\nShall I continue? Say 'continue'.", "o06")
        self.assertTrue(run["askedContinue"])

    def test_paste_answers(self):
        prompt, last = cal.paste_prompt(40000)
        whole = cal.analyze_paste(paste_answer(395), "p40", last, len(prompt))
        self.assertEqual(whole["status"], "COMPLETE")
        cut = cal.analyze_paste("ULTIMA = L0300", "p40", last, len(prompt))
        self.assertEqual((cut["status"], cut["sawLine"], cut["visibleChars"]), ("PASTE_CUT", 300, 300 * cal.LINE_CHARS + len(cal.PASTE_HEAD)))
        self.assertEqual(cal.analyze_paste(paste_answer(500), "p40", last, len(prompt))["status"], "WRONG_NUMBER")
        self.assertEqual(cal.analyze_paste("I see a long list.", "p40", last, len(prompt))["status"], "NO_REPLY_IN_FORMAT")


class ConclusionTests(unittest.TestCase):
    def runs(self, outputs: dict, pastes: dict, owner=None):
        found_o = [cal.analyze_output(text, test) | {"ownerCutOff": bool((owner or {}).get(test))} for test, text in outputs.items()]
        found_p = []
        for test, text in pastes.items():
            prompt, last = cal.paste_prompt(cal.PASTE_TESTS[test])
            found_p.append(cal.analyze_paste(text, test, last, len(prompt)))
        return found_o, found_p

    def meta(self, **extra):
        return {"plan": "free", "modelShown": "m", **extra}

    def test_a_chat_that_never_cut_gets_eighty_percent_of_its_largest_complete_answer(self):
        o, p = self.runs({t: output_answer(t) for t in ("o06", "o12", "o30", "o60")}, {"p40": paste_answer(395), "p80": paste_answer(795)})
        verdict = cal.conclude("chatgpt", o, p, self.meta())
        self.assertEqual((verdict["outputBudgetChars"], verdict["limitFound"]), (48000, False))
        self.assertEqual((verdict["maxPasteChars"], verdict["pasteLimitFound"]), (79901, False))
        self.assertTrue(verdict["calibrated"], verdict["missing"])
        self.assertEqual(verdict["patch"], {"outputBudgetChars": 48000, "maxPasteChars": 79901, "calibrated": True})

    def test_a_cut_gives_eighty_percent_of_where_it_stopped_rounded_down_to_500(self):
        o, p = self.runs({"o06": output_answer("o06"), "o12": output_answer("o12", lines=87)}, {"p40": paste_answer(395)})
        verdict = cal.conclude("gemini", o, p, self.meta())
        self.assertEqual((verdict["outputBase"], verdict["limitFound"]), (8700, True))
        self.assertEqual(verdict["outputBudgetChars"], 6500)        # 6960 -> 6500

    def test_a_cut_paste_gives_ninety_percent_of_what_the_chat_saw(self):
        o, p = self.runs({"o06": output_answer("o06")}, {"p40": "ULTIMA=L0300"})
        verdict = cal.conclude("kimi", o, p, self.meta())
        seen = 300 * cal.LINE_CHARS + len(cal.PASTE_HEAD)
        self.assertEqual((verdict["maxPasteChars"], verdict["pasteLimitFound"]), (int(seen * 0.9 // 500 * 500), True))

    def test_the_owner_saying_it_was_cut_counts_even_when_the_lines_look_whole(self):
        o, p = self.runs({"o06": output_answer("o06"), "o12": output_answer("o12")}, {"p40": paste_answer(395)}, owner={"o12": True})
        verdict = cal.conclude("grok", o, p, self.meta())
        self.assertEqual((verdict["limitFound"], verdict["outputBase"]), (True, 12000))

    def test_an_answer_below_the_minimum_is_reported(self):
        o, p = self.runs({"o06": output_answer("o06", lines=30)}, {"p40": paste_answer(395)})
        verdict = cal.conclude("deepseek", o, p, self.meta())
        self.assertEqual(verdict["outputBudgetChars"], 2000)
        self.assertTrue(verdict["belowMinimum"])

    def test_a_bigger_complete_answer_than_a_cut_one_is_refused_as_unstable(self):
        small_cut = cal.analyze_output(output_answer("o12", lines=40), "o12") | {"ownerCutOff": False}
        big_ok = cal.analyze_output(output_answer("o30"), "o30") | {"ownerCutOff": False}
        _, p = self.runs({}, {"p40": paste_answer(395)})
        verdict = cal.conclude("claude", [small_cut, big_ok], p, self.meta())
        self.assertFalse(verdict["calibrated"])
        self.assertTrue(any("disagree" in m for m in verdict["missing"]), verdict["missing"])

    def test_missing_plan_model_or_tests_refuse_the_target_with_the_reason(self):
        o, p = self.runs({"o06": output_answer("o06")}, {"p40": paste_answer(395)})
        verdict = cal.conclude("chatgpt", o, p, {})
        self.assertFalse(verdict["calibrated"])
        self.assertEqual(verdict["patch"], {})
        self.assertEqual(len(verdict["missing"]), 2)
        self.assertTrue(any("plan" in m for m in verdict["missing"]) and any("model" in m for m in verdict["missing"]))
        empty_o, no_paste = self.runs({"o06": "I cannot."}, {"p40": "no idea"})
        refused = cal.conclude("chatgpt", empty_o, no_paste, self.meta())
        self.assertFalse(refused["calibrated"])
        self.assertEqual(len(refused["missing"]), 2)

    def test_a_chat_that_turns_a_paste_into_an_attachment_chip_needs_no_paste_number(self):
        o, _ = self.runs({"o06": output_answer("o06")}, {})
        verdict = cal.conclude("chatgpt", o, [], self.meta(pasteViaAttachmentChip=True))
        self.assertTrue(verdict["calibrated"], verdict["missing"])
        self.assertNotIn("maxPasteChars", verdict["patch"])


class CalibrateCommandTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)
        self.kit = self.dir / "kit"
        (self.kit / "answers").mkdir(parents=True)
        self.targets = self.dir / "relay-targets.json"
        shutil.copyfile(rt.DEFAULT_TARGETS_PATH, self.targets)
        self.original = self.targets.read_text(encoding="utf-8")

    def answer(self, name: str, text: str) -> None:
        (self.kit / "answers" / f"{name}.txt").write_text(text, encoding="utf-8")

    def full_run(self, target: str, cut_lines=None) -> None:
        for test in ("o06", "o12"):
            self.answer(f"{target}-{test}", output_answer(test, lines=cut_lines if (cut_lines and test == "o12") else None))
        self.answer(f"{target}-p40", paste_answer(395))

    def results(self, data: dict) -> None:
        (self.kit / "results.json").write_text(json.dumps(data), encoding="utf-8")

    def run_cli(self, *extra):
        root = argparse.ArgumentParser()
        ai = root.add_subparsers(dest="c").add_parser("ai")
        relay_cli.add_arguments(ai.add_subparsers(dest="s"))
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            code = relay_cli.run(root.parse_args(["ai", "relay", "calibrate", "--from", str(self.kit), "--targets", str(self.targets), *extra]))
        return code, buf.getvalue()

    def profile(self, target: str) -> dict:
        return {p["id"]: p for p in rt.profiles(self.targets)}[target]

    def test_a_conclusive_target_gets_its_numbers_and_calibrated_and_nothing_else_changes(self):
        self.full_run("gemini", cut_lines=87)
        self.full_run("claude")
        self.results(results_for("gemini", "claude"))
        code, text = self.run_cli()
        self.assertEqual(code, 0, text)
        gemini, claude = self.profile("gemini"), self.profile("claude")
        self.assertEqual((gemini["calibrated"], gemini["outputBudgetChars"], gemini["maxPasteChars"]), (True, 6500, 39901))
        self.assertEqual((claude["calibrated"], claude["outputBudgetChars"]), (True, 9500))   # complete up to 12000 -> 9600 -> 9500
        untouched = self.profile("chatgpt")
        self.assertEqual((untouched["calibrated"], untouched["outputBudgetChars"], untouched["maxPasteChars"]), (False, 24000, 40000))
        before, after = json.loads(self.original), json.loads(self.targets.read_text(encoding="utf-8"))
        self.assertEqual(before["defaults"], after["defaults"])
        self.assertEqual(before["_comment"], after["_comment"])
        for old, new in zip(before["targets"], after["targets"]):
            changed = {k for k in set(old) | set(new) if old.get(k) != new.get(k)}
            self.assertLessEqual(changed, {"calibrated", "outputBudgetChars", "maxPasteChars"}, old["id"])
        changed_lines = [ln for a, ln in zip(self.original.splitlines(), self.targets.read_text(encoding="utf-8").splitlines()) if a != ln]
        self.assertEqual(len(changed_lines), 2, "the file keeps its layout: one edited line per calibrated target")

    def test_a_dry_run_shows_the_diff_and_writes_nothing(self):
        self.full_run("gemini")
        self.results(results_for("gemini"))
        code, text = self.run_cli("--dry-run")
        self.assertEqual(code, 0)
        self.assertIn("dry run", text)
        self.assertIn('+    { "id": "gemini"', text)
        self.assertEqual(self.targets.read_text(encoding="utf-8"), self.original)

    def test_a_target_without_plan_and_model_is_refused_and_does_not_block_the_others(self):
        self.full_run("gemini")
        self.full_run("claude")
        self.results({"targets": {**results_for("gemini")["targets"], "claude": {"tests": {}}}})
        code, text = self.run_cli("--json")
        report = json.loads(text)
        self.assertEqual(code, 0)
        self.assertEqual([a["target"] for a in report["accepted"]], ["gemini"])
        self.assertEqual([r["target"] for r in report["refused"]], ["claude"])
        self.assertTrue(any("plan" in m for m in report["refused"][0]["missing"]))
        self.assertTrue(self.profile("gemini")["calibrated"])
        self.assertFalse(self.profile("claude")["calibrated"])
        self.assertEqual(self.profile("claude")["outputBudgetChars"], 24000)

    def test_nothing_conclusive_exits_one_and_writes_nothing(self):
        self.full_run("gemini")      # no results.json at all: no plan, no model
        code, text = self.run_cli()
        self.assertEqual(code, 1)
        self.assertIn("REFUSED", text)
        self.assertEqual(self.targets.read_text(encoding="utf-8"), self.original)

    def test_a_target_the_file_does_not_know_is_refused(self):
        self.full_run("nosuchchat")
        self.results(results_for("nosuchchat"))
        code, text = self.run_cli("--json")
        self.assertEqual(code, 1)
        self.assertIn("not in", json.loads(text)["refused"][0]["missing"][0])

    def test_a_results_file_can_be_given_instead_of_the_folder_and_odd_names_are_listed_not_fatal(self):
        self.full_run("gemini")
        self.answer("notes", "my notes")
        self.results(results_for("gemini"))
        self.kit = self.kit / "results.json"
        code, text = self.run_cli("--json")
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(text)["ignoredFiles"], ["notes.txt"])

    def test_an_empty_answers_folder_is_an_error_not_a_silent_success(self):
        code, text = self.run_cli()
        self.assertEqual((code, text), (2, ""))

    def test_patching_in_place_and_the_full_rewrite_agree(self):
        patches = {"gemini": {"outputBudgetChars": 6500, "maxPasteChars": 30000, "calibrated": True},
                   "google-ai-mode": {"outputBudgetChars": 3000, "maxPasteChars": 7000, "calibrated": True}}
        in_place = json.loads(cal.patch_targets_text(self.original, patches))
        expected = json.loads(self.original)
        for item in expected["targets"]:
            item.update(patches.get(item["id"], {}))
        self.assertEqual(in_place, expected)


if __name__ == "__main__":
    unittest.main()
