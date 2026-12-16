import json
import os
import tempfile
import unittest
from unittest import mock

import cleanup

REPO = "GetStream/stream-video-android"
BANNER = "> [!IMPORTANT]\n> **`v1.40.0` is published to the Stream Maven repository.**\n\n"


def notes(prs=(1, 2, 3), **overrides):
    """Valid notes that cite every PR in `prs`."""
    base = {
        "highlights": ["Joins are more reliable."],
        "upgrade_notes": [
            {"type": "new_default", "change": "Default is 10s | was 5s.",
             "what_to_do": "If you rely on 5s, set it explicitly.", "prs": [prs[0]]},
        ],
        "items": [
            {"section": "bug_fixes", "group": None, "text": "Joins retry.", "prs": [prs[1]]},
            {"section": "internal", "group": None, "text": "CI update", "prs": list(prs[2:])},
        ],
    }
    base.update(overrides)
    return base


class FactsTest(unittest.TestCase):
    def test_pr_numbers_come_from_squash_subjects_once_each(self):
        log = "Fix a thing (#12)\nMerge remote-tracking branch 'x'\n[skip ci] Update SDK sizes\nAgain (#12)\nOther (#7)"
        self.assertEqual(cleanup.pr_numbers_from_log(log), [12, 7])

    def test_previous_tag_skips_pre_releases_for_a_stable_tag(self):
        tags = ["v1.41.0", "v1.41.0-beta", "v1.40.0", "v1.39.0"]
        self.assertEqual(cleanup.previous_tag("v1.41.0", tags), "v1.40.0")
        self.assertEqual(cleanup.previous_tag("v1.41.0-beta", tags), "v1.40.0")
        self.assertIsNone(cleanup.previous_tag("v1.39.0", tags))

    def test_sanitize_removes_tickets_escalation_notes_and_comments(self):
        text = "Refs [AND-1](https://linear.app/stream/issue/AND-1)\nShows an avatar (customer-escalated).\n<!-- hidden -->"
        self.assertEqual(cleanup.sanitize(text), "Shows an avatar.")

    def test_pr_sections_keep_only_goal_and_implementation(self):
        body = "### Goal\nWhy\n### Implementation\n- How\n### Testing\nran tests\n### Checklist\n- [x] done"
        self.assertEqual(cleanup.pr_sections(body), {"Goal": "Why", "Implementation": "- How"})

    def test_bot_authored_release_prs_are_excluded_but_dependabot_is_not(self):
        release_bot = {"labels": [], "author": {"login": "app/stream-android-release-bot"}}
        dependabot = {"labels": [], "author": {"login": "app/dependabot", "is_bot": True}}
        ignored = {"labels": ["pr:ignore-for-release"], "author": {"login": "someone"}}
        self.assertTrue(cleanup.is_excluded(release_bot))
        self.assertFalse(cleanup.is_excluded(dependabot))
        self.assertTrue(cleanup.is_excluded(ignored))
        self.assertTrue(cleanup.is_bot(dependabot["author"]))

    def test_api_summary_counts_generated_adapters_without_listing_them(self):
        diff = "\n".join([
            "--- a/x.api", "+++ b/x.api", "@@ -1 +1 @@ JsonAdapter",
            "+public final class a/FooJsonAdapter {", "+\tpublic fun toJson ()V", "+}",
            "+public final class a/NewApi {", "-public final class a/OldApi {",
        ])
        summary = cleanup.summarize_api_diff(diff)
        self.assertEqual(summary["generated_json_adapter_lines"], 1)
        self.assertEqual(summary["added_sample"], ["public fun toJson ()V", "public final class a/NewApi {"])

    def test_api_removals_ignore_moved_lines_and_group_by_class(self):
        before = cleanup.parse_api_dump(
            "public final class a/Call {\n\tpublic final fun join (Z)V\n\tpublic final fun leave ()V\n}\n"
            "public final class a/Gone {\n}\n"
            "public final class a/FooJsonAdapter {\n\tpublic fun toJson ()V\n}\n")
        after = cleanup.parse_api_dump(
            "public final class a/Call {\n\tpublic final fun leave ()V\n\tpublic final fun join (ZZ)V\n}\n")
        removals = cleanup.api_removals(before, after)
        self.assertEqual(removals, [
            {"class": "a.Call", "removed_class": False, "removed": [], "signature_changed": ["join"]},
            {"class": "a.Gone", "removed_class": True, "removed": [], "signature_changed": []},
        ])

    def test_opening_a_final_member_is_not_a_removal(self):
        before = cleanup.parse_api_dump("public final class a/S {\n\tpublic final fun connect ()V\n}\n")
        after = cleanup.parse_api_dump("public class a/S {\n\tpublic fun connect ()V\n}\n")
        self.assertEqual(cleanup.api_removals(before, after), [])

    def test_file_facades_are_named_after_their_functions(self):
        self.assertEqual(cleanup.simple_name("a.b.LivestreamPlayerKt"), "LivestreamPlayer")

    def test_default_changes_pair_old_and_new_values(self):
        diff = "\n".join([
            "--- a/core/StreamVideoBuilder.kt", "+++ b/core/StreamVideoBuilder.kt",
            "-    private val connectionTimeoutInMs: Long = 10_000,",
            "+    private val connectionTimeoutInMs: Long = 5_000,",
            "-    val retries = foo()", "+    val retries = bar()",
            "+    const val NEW_ONLY = 3",
            "-        isConnected = false", "+        isConnected = true",
            "-    val message = \"left after $a\"", "+    val message = \"left after $b\"",
        ])
        with mock.patch.object(cleanup, "run", return_value=diff):
            changes = cleanup.default_changes("v1", "v2")
        self.assertEqual(changes, [{"file": "core/StreamVideoBuilder.kt", "name": "connectionTimeoutInMs",
                                    "before": "10_000", "after": "5_000"}])

    def test_a_default_moved_into_a_constant_reports_the_constant_value(self):
        diff = "\n".join([
            "--- a/core/StreamVideoClient.kt", "+++ b/core/StreamVideoClient.kt",
            "+internal const val DEFAULT_TIMEOUT_MS = 10_000L",
            "--- a/core/StreamVideoBuilder.kt", "+++ b/core/StreamVideoBuilder.kt",
            "-    private val timeoutInMs: Long = 5_000,",
            "+    private val timeoutInMs: Long = DEFAULT_TIMEOUT_MS,",
        ])
        with mock.patch.object(cleanup, "run", return_value=diff):
            changes = cleanup.default_changes("v1", "v2")
        self.assertEqual([(c["name"], c["before"], c["after"]) for c in changes], [("timeoutInMs", "5_000", "10_000L")])

    def test_reordered_dump_has_no_removals(self):
        dump = "public final class a/A {\n\tpublic fun x ()V\n}\npublic final class a/B {\n}\n"
        reordered = "public final class a/B {\n}\npublic final class a/A {\n\tpublic fun x ()V\n}\n"
        self.assertEqual(cleanup.api_removals(cleanup.parse_api_dump(dump), cleanup.parse_api_dump(reordered)), [])


class ValidateTest(unittest.TestCase):
    def test_complete_notes_pass(self):
        self.assertEqual(cleanup.validate(notes(), [1, 2, 3], allow_breaking=False), [])

    def test_missing_and_unknown_prs_are_reported(self):
        problems = cleanup.validate(notes(), [1, 2, 3, 4], allow_breaking=False)
        self.assertTrue(any("#4" in p for p in problems))
        problems = cleanup.validate(notes(), [1, 2], allow_breaking=False)
        self.assertTrue(any("not part of this release" in p and "#3" in p for p in problems))

    def test_entries_without_a_pr_are_rejected(self):
        bad = notes(items=[{"section": "new", "group": None, "text": "Something", "prs": []}])
        problems = cleanup.validate(bad, [1], allow_breaking=False)
        self.assertTrue(any("without a pull request" in p for p in problems))

    def test_wording_rules(self):
        for text in [
            "\u26a0\ufe0f Heads up",
            "Please re-test your app",
            "Make sure you update",
            "Fixed for customer X",
            "Parity with iOS",
            "See https://linear.app/stream/issue/AND-1",
        ]:
            with self.subTest(text=text):
                bad = notes(highlights=[text])
                self.assertTrue(cleanup.validate(bad, [1, 2, 3], allow_breaking=False))

    def test_upgrade_notes_need_an_action(self):
        for action in ("None.", "none", "No action needed.", "N/A"):
            with self.subTest(action=action):
                note = {"type": "corrected", "change": "Modifier applied once.", "what_to_do": action, "prs": [1]}
                problems = cleanup.validate(notes(upgrade_notes=[note]), [1, 2, 3], allow_breaking=False)
                self.assertTrue(any("without an action" in p for p in problems))

    def test_entries_over_the_cap_are_rejected(self):
        long = notes(items=[
            {"section": "bug_fixes", "group": None, "text": "word " * (cleanup.ENTRY_WORD_CAP + 1), "prs": [2]},
            {"section": "internal", "group": None, "text": "CI", "prs": [3]},
        ])
        problems = cleanup.validate(long, [1, 2, 3], allow_breaking=False)
        self.assertTrue(any("entry over 35 words" in p for p in problems))

    def test_notes_over_the_ceiling_are_rejected(self):
        many = notes(items=[
            {"section": "bug_fixes", "group": None, "text": "word " * 30, "prs": [2]},
            {"section": "internal", "group": None, "text": "CI", "prs": [3]},
        ])
        problems = cleanup.validate(many, [1, 2, 3], False, word_count=lambda n: cleanup.WORD_CEILING + 1)
        self.assertTrue(any("under 600" in p for p in problems))

    def test_internal_entries_do_not_count_toward_the_budget(self):
        internal = notes(items=[
            {"section": "bug_fixes", "group": None, "text": "Joins retry.", "prs": [2]},
            {"section": "internal", "group": None, "text": "word " * 1000, "prs": [3]},
        ])
        self.assertEqual(cleanup.validate(internal, [1, 2, 3], False, word_count=lambda n: 10), [])

    def test_readable_words_skip_internal_links_and_the_changelog(self):
        markdown = ("## Highlights\n\nJoins are faster.\n\n- Fix. ([#1](https://github.com/x/pull/1))\n\n"
                    "<details>\n<summary>Internal</summary>\n\n- lots of words here\n</details>\n\n"
                    "**Full Changelog**: https://github.com/x/compare/a...b\n")
        self.assertEqual(cleanup.readable_words(markdown), 7)  # "(#1)" reads as two tokens

    def test_upgrade_notes_do_not_count_toward_the_budget(self):
        rows = [{"type": "behavior_change", "change": "word " * 40, "what_to_do": "If x, do y.", "prs": [1]}] * 20
        self.assertEqual(cleanup.validate(notes(upgrade_notes=rows), [1, 2, 3], allow_breaking=False), [])

    def test_a_pr_cited_by_two_entries_is_rejected(self):
        twice = notes(items=[
            {"section": "new", "group": None, "text": "A helper.", "prs": [2]},
            {"section": "bug_fixes", "group": None, "text": "A fix.", "prs": [2, 3]},
        ])
        problems = cleanup.validate(twice, [1, 2, 3], allow_breaking=False)
        self.assertTrue(any("more than one entry" in p and "#2" in p for p in problems))

    def test_api_removals_need_a_binary_change_note(self):
        removals = [{"class": "a.Call", "removed_class": False, "removed": [], "signature_changed": ["join"]}]
        problems = cleanup.validate(notes(), [1, 2, 3], False, removals)
        self.assertTrue(any("Call" in p and "binary_change" in p for p in problems))
        disclosed = notes(upgrade_notes=[{"type": "binary_change", "change": "`Call.join` has a new parameter.",
                                          "what_to_do": "If a library calls it, rebuild it.", "prs": [1]}])
        self.assertEqual(cleanup.validate(disclosed, [1, 2, 3], False, removals), [])

    def test_breaking_needs_the_label(self):
        bad = notes(highlights=["A breaking change"])
        self.assertTrue(cleanup.validate(bad, [1, 2, 3], allow_breaking=False))
        self.assertEqual(cleanup.validate(bad, [1, 2, 3], allow_breaking=True), [])


class RenderTest(unittest.TestCase):
    def render(self, **kwargs):
        args = dict(notes=notes(), repo=REPO, tag="v1.40.0", previous="v1.39.0", prefix=BANNER, contributors=["alice"])
        args.update(kwargs)
        return cleanup.render(**args)

    def test_banner_marker_links_and_changelog_are_deterministic(self):
        out = self.render()
        self.assertTrue(out.startswith(BANNER + cleanup.MARKER))
        for number in (1, 2, 3):
            self.assertIn(f"[#{number}](https://github.com/{REPO}/pull/{number})", out)
        self.assertIn("Thanks to @alice.", out)
        self.assertTrue(out.rstrip().endswith("compare/v1.39.0...v1.40.0"))

    def test_upgrade_notes_are_ordered_by_risk(self):
        ordered = notes(upgrade_notes=[
            {"type": "corrected", "change": "Fixed.", "what_to_do": "If x, y.", "prs": [1]},
            {"type": "binary_change", "change": "Removed.", "what_to_do": "If x, y.", "prs": [1]},
        ])
        out = self.render(notes=ordered)
        self.assertIn("| Type | Change | What to do |", out)
        self.assertLess(out.index("| Binary change |"), out.index("| Corrected |"))

    def test_table_cells_escape_pipes(self):
        self.assertIn("Default is 10s \\| was 5s.", self.render())

    def test_internal_entries_are_collapsed_and_empty_sections_are_omitted(self):
        out = self.render()
        self.assertIn("<details>", out)
        self.assertNotIn("## New", out)

    def test_groups_become_subheadings(self):
        grouped = notes(items=[
            {"section": "bug_fixes", "group": "Ringing", "text": "Fix one.", "prs": [2]},
            {"section": "bug_fixes", "group": "Audio", "text": "Fix two.", "prs": [3]},
        ])
        out = self.render(notes=grouped)
        self.assertLess(out.index("### Ringing"), out.index("### Audio"))

    def test_prefix_is_found_in_every_known_body_shape(self):
        original = BANNER + "<!-- Release notes generated using configuration -->\n\n## What's Changed\n* x"
        cleaned = BANNER + cleanup.MARKER + "\n\n## Highlights\n"
        manual = BANNER + "## Highlights\n- x"
        for body in (original, cleaned, manual):
            self.assertEqual(cleanup.release_prefix(body), BANNER)
        self.assertEqual(cleanup.release_prefix(""), "")


class GenerateTest(unittest.TestCase):
    def test_a_failed_answer_is_retried_with_the_problems_listed(self):
        answers = [notes(prs=(1, 2)), notes()]
        seen = []

        def ask(messages):
            seen.append(messages)
            return answers[len(seen) - 1]

        result = cleanup.generate({"facts": 1}, [1, 2, 3], False, ask)
        self.assertEqual(result, answers[1])
        self.assertIn("#3", seen[1][-1]["content"])

    def test_two_failed_answers_raise(self):
        with self.assertRaises(ValueError):
            cleanup.generate({}, [1, 2, 3, 4], False, lambda messages: notes())


class MainTest(unittest.TestCase):
    """A rejected answer must not publish anything, and the next run must still work."""

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.out = os.path.join(self.dir.name, "notes.md")
        self.gh_output = os.path.join(self.dir.name, "output")
        env = mock.patch.dict(os.environ, {"GITHUB_OUTPUT": self.gh_output, "GITHUB_STEP_SUMMARY": ""})
        env.start()
        self.addCleanup(env.stop)

    def write(self, name, payload):
        path = os.path.join(self.dir.name, name)
        with open(path, "w") as handle:
            json.dump(payload, handle)
        return path

    def run_main(self, body, llm_file):
        release = json.dumps({"body": body, "isDraft": False})
        prs = [{"number": n, "labels": [], "author": {"login": "alice"}} for n in (1, 2, 3)]
        with mock.patch.object(cleanup, "run", return_value=release), \
                mock.patch.object(cleanup, "list_tags", return_value=["v1.40.0", "v1.39.0"]), \
                mock.patch.object(cleanup, "collect_facts", return_value=({}, prs, ["alice"])):
            return cleanup.main(["v1.40.0", "--repo", REPO, "--out", self.out, "--llm-response", llm_file])

    def generated(self):
        if not os.path.exists(self.gh_output):
            return None
        return open(self.gh_output).read()

    def test_invalid_answer_writes_nothing_and_the_next_run_succeeds(self):
        original = BANNER + "<!-- Release notes generated -->\n## What's Changed\n"
        with self.assertRaises(ValueError):
            self.run_main(original, self.write("bad.json", notes(prs=(1, 2))))
        self.assertFalse(os.path.exists(self.out))
        self.assertNotIn("generated=true", self.generated() or "")

        self.assertEqual(self.run_main(original, self.write("good.json", notes())), 0)
        self.assertIn("generated=true", self.generated())
        self.assertTrue(open(self.out).read().startswith(BANNER + cleanup.MARKER))

    def test_already_cleaned_notes_are_skipped(self):
        release = json.dumps({"body": cleanup.MARKER, "isDraft": False})
        with mock.patch.object(cleanup, "run", return_value=release):
            code = cleanup.main(["v1.40.0", "--repo", REPO, "--out", self.out, "--skip-if-cleaned"])
        self.assertEqual(code, 0)
        self.assertIn("generated=false", self.generated())
        self.assertFalse(os.path.exists(self.out))

    def test_unexpected_tags_are_rejected(self):
        with self.assertRaises(SystemExit):
            cleanup.main(["main", "--repo", REPO, "--out", self.out])


if __name__ == "__main__":
    unittest.main()
