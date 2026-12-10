"""Run: python3 -I tooling/foundation-bump/test_foundation_bump.py"""
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from foundation_bump import bumped  # noqa: E402

GRADLE = ('// foundation - LATEST development version\n'
          'version.foundation = "5.46.8"\n'
          'version.foundation_release = "5.27.0-RC5"\n')


class Bumped(unittest.TestCase):
    def test_newer_release_moves_only_the_develop_line(self):
        self.assertEqual(bumped(GRADLE, "5.46.10"),
                         GRADLE.replace('foundation = "5.46.8"', 'foundation = "5.46.10"'))

    def test_same_or_older_release_does_nothing(self):
        self.assertIsNone(bumped(GRADLE, "5.46.8"))
        self.assertIsNone(bumped(GRADLE, "5.46.7"))

    def test_numeric_not_text_order(self):
        self.assertIsNotNone(bumped(GRADLE.replace("5.46.8", "5.46.9"), "5.46.10"))

    def test_hand_set_suffix_is_left_alone(self):
        self.assertIsNone(bumped(GRADLE.replace('"5.46.8"', '"5.46.8-LOCAL"'), "5.46.9"))

    def test_non_plain_release_is_ignored(self):
        self.assertIsNone(bumped(GRADLE, "5.47.0-RC1"))

    def test_missing_line_fails_loudly(self):
        with self.assertRaises(ValueError):
            bumped("version.foundation_release = \"1.0.0\"\n", "5.46.9")


if __name__ == "__main__":
    unittest.main()
