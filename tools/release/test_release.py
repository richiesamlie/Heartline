# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Unit tests for tools/release/release.py."""
import datetime
import io
import pathlib
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import release  # noqa: E402


class InlineHtmlTests(unittest.TestCase):
    def test_escapes_html_and_quotes_in_href(self):
        out = release.inline_html('See <script> and [docs](https://example.com/"x")')
        self.assertIn("&lt;script&gt;", out)
        self.assertIn('<a href="https://example.com/&quot;x&quot;">docs</a>', out)

    def test_does_not_link_mentions_inside_code_or_links(self):
        out = release.inline_html("Keep `@Param` and [@alice](https://example.com/@alice) intact, thank @bob")
        self.assertIn("<code>@Param</code>", out)
        self.assertIn('<a href="https://example.com/@alice">@alice</a>', out)
        self.assertNotIn("https://github.com/Param", out)
        self.assertNotIn("https://github.com/alice", out)
        self.assertIn('<a href="https://github.com/bob">@bob</a>', out)

    def test_bold_and_links_coexist(self):
        out = release.inline_html("**Bold** item with [note](https://github.com/a/b)")
        self.assertEqual(out, '<b>Bold</b> item with <a href="https://github.com/a/b">note</a>')


class TelegramMessageTests(unittest.TestCase):
    def test_huge_summary_room_underflow_stays_within_limit(self):
        summary = "word " * 1200  # ~6000 chars -> makes room <= 0
        notes = "### New\n- Something nice"
        msg = release.telegram_message(
            "1.0.0",
            "stable",
            notes,
            "https://github.com/richiesamlie/Heartline/releases/tag/v1.0.0",
            summary,
        )
        self.assertLessEqual(len(msg), release.TELEGRAM_LIMIT)
        self.assertIn('href="https://github.com/richiesamlie/Heartline/releases/tag/v1.0.0"', msg)
        self.assertIn("full notes</a>", msg)

    def test_single_long_line_truncates_without_splitting_html_tags(self):
        notes = "- " + ("<b>taggy & text</b> " * 400)
        msg = release.telegram_message(
            "1.0.0-beta.1",
            "beta",
            notes,
            "https://github.com/richiesamlie/Heartline/releases/tag/v1.0.0-beta.1",
            "Short summary.",
        )
        self.assertLessEqual(len(msg), release.TELEGRAM_LIMIT)
        self.assertEqual(msg.count("<a "), msg.count("</a>"))

    def test_multiline_truncates_on_line_boundary(self):
        notes = "### New\n" + "\n".join(f"- Bullet item number {i} with extra text padding" for i in range(150))
        msg = release.telegram_message(
            "1.0.0",
            "stable",
            notes,
            "https://github.com/richiesamlie/Heartline/releases/tag/v1.0.0",
            "Short summary.",
        )
        self.assertLessEqual(len(msg), release.TELEGRAM_LIMIT)
        self.assertIn("… <a href=", msg)


class ChangelogTests(unittest.TestCase):
    def test_inserts_below_unreleased_and_uses_utc_date(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp) / "CHANGELOG.md"
            p.write_text(
                "# Changelog\n\n## Unreleased\n\n- Pending work\n\n## 1.0.0 — 2026-10-01\n\n- Old\n",
                encoding="utf-8",
            )
            fake_now = datetime.datetime(2026, 12, 7, 23, 55, tzinfo=datetime.timezone.utc)
            with mock.patch.object(release.datetime, "datetime") as dt_mock:
                dt_mock.now.return_value = fake_now
                dt_mock.side_effect = lambda *a, **kw: datetime.datetime(*a, **kw)
                release.add_to_changelog(str(p), "1.1.0", "### New\n- Added feature")
            text = p.read_text(encoding="utf-8")
            self.assertLess(text.index("## Unreleased"), text.index("## 1.1.0 — 2026-12-07"))
            self.assertLess(text.index("## 1.1.0 — 2026-12-07"), text.index("## 1.0.0 — 2026-10-01"))

    def test_replaces_existing_version_even_without_trailing_space(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp) / "CHANGELOG.md"
            p.write_text("# Changelog\n\n## 1.1.0\n\n- Stale\n\n## 1.0.0 — 2026-10-01\n\n- Old\n", encoding="utf-8")
            release.add_to_changelog(str(p), "1.1.0", "### New\n- Fresh")
            text = p.read_text(encoding="utf-8")
            self.assertNotIn("- Stale", text)
            self.assertIn("- Fresh", text)
            self.assertEqual(text.count("## 1.1.0"), 1)

    def test_changelog_base_skips_unreleased_without_missing_tag_note(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp) / "CHANGELOG.md"
            p.write_text("# Changelog\n\n## Unreleased\n\n- Pending\n\n## 1.0.0 — 2026-10-01\n\n- Released\n", encoding="utf-8")
            stderr = io.StringIO()
            with mock.patch.object(release, "git", return_value="v1.0.0"), mock.patch("sys.stderr", stderr):
                base = release.changelog_base(str(p), "1.1.0")
            self.assertEqual(base, "v1.0.0")
            self.assertEqual(stderr.getvalue(), "")


class VersionCodeAndSafetyTests(unittest.TestCase):
    def test_version_code_avoids_same_minute_collision_when_min_code_passed(self):
        t = release.CODE_EPOCH + 100 * 60 + 15
        self.assertEqual(release.version_code(now=t), 100)
        self.assertEqual(release.version_code(now=t, min_code=100), 101)
        self.assertEqual(release.version_code(now=t, min_code=99), 100)

    def test_redact_secret_strips_telegram_token(self):
        token = "123456:ABC-SecretToken"
        err = f"urlopen error: https://api.telegram.org/bot{token}/sendMessage timed out"
        redacted = release.redact_secret(err, token)
        self.assertNotIn(token, redacted)
        self.assertIn("[REDACTED]", redacted)

    def test_safe_ref_rejects_flag_injection(self):
        with self.assertRaises(SystemExit):
            release._safe_ref("--upload-pack=evil", "previous")
        with self.assertRaises(SystemExit):
            release._safe_ref("", "tag")
        self.assertEqual(release._safe_ref("v1.0.0-beta.1", "tag"), "v1.0.0-beta.1")


if __name__ == "__main__":
    unittest.main()
