import unittest
from unittest.mock import call, patch

from tools import check_integrated_nv as nv


class IntegratedVersionTest(unittest.TestCase):
    def test_integration_uses_pre_push_tip_even_with_multiple_commits(self):
        before = "a" * 40
        with patch.object(nv, "git", side_effect=[b"99\n", b"100\n"]) as git:
            self.assertIn("99 -> 100", nv.check("refs/heads/main", before))
            self.assertEqual(git.call_args_list, [
                call("cat-file", "blob", before + ":NV.txt"),
                call("cat-file", "blob", "HEAD:NV.txt"),
            ])

    def test_main_rejects_reuse_rollback_and_gaps(self):
        for new in (b"18\n", b"17\n", b"20\n"):
            with self.subTest(new=new), patch.object(nv, "git", side_effect=[b"18\n", new]):
                with self.assertRaisesRegex(ValueError, "Expected NV 19"):
                    nv.check("refs/heads/main", "b" * 40)

    def test_candidate_revisions_use_the_same_main_base(self):
        for new, message in [(b"18\n", "work branch"), (b"19\n", "candidate verified")]:
            with self.subTest(new=new), patch.object(nv, "git", side_effect=[b"c" * 40 + b"\n", b"18\n", new]) as git:
                self.assertIn(message, nv.check("refs/heads/task/test", "d" * 40))
                self.assertEqual(git.call_args_list[0], call("merge-base", "HEAD", "refs/remotes/origin/main"))
                self.assertEqual(git.call_args_list[1], call("cat-file", "blob", "c" * 40 + ":NV.txt"))
        with patch.object(nv, "git", side_effect=[b"c" * 40, b"18\n", b"20\n"]):
            with self.assertRaises(ValueError):
                nv.check("refs/heads/task/test", "d" * 40)

    def test_missing_base_or_noncanonical_number_fails_closed(self):
        for invalid in ("", "0" * 40, "HEAD", "-p"):
            with self.subTest(base=invalid), self.assertRaises(ValueError):
                nv.check("refs/heads/main", invalid)
        for data in (b"", b"01\n", b"0\n", b"17", b"17 \n", b"17\r\n", b"17\n\n"):
            with self.subTest(data=data), self.assertRaises(ValueError):
                nv.number(data)
