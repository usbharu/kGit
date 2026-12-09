#!/usr/bin/env python3
"""Regression tests for mutation-thresholds.py."""

import json
import os
import subprocess
import sys
import tempfile
import unittest

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "mutation-thresholds.py")
PROFILE = "pure"
PACKAGE = "org.kgit.core.util"
POINT = "org.kgit.core.util.Hex_1"


class MutationThresholdsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.results = os.path.join(self.temp.name, "results")
        os.makedirs(self.results)
        self.config = os.path.join(self.temp.name, "thresholds.json")
        self.write_config({PACKAGE: 0.7})

    def write_config(self, thresholds):
        with open(self.config, "w", encoding="utf-8") as handle:
            json.dump({PROFILE: thresholds}, handle)

    def write_result(self, name, status, point_id=POINT):
        path = os.path.join(self.results, name)
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(
                {
                    "testClass": "fixture",
                    "mutations": [
                        {
                            "pointId": point_id,
                            "variantIndex": 0,
                            "status": status,
                            "killedBy": [],
                        }
                    ],
                },
                handle,
            )

    def run_script(self):
        return subprocess.run(
            [
                sys.executable,
                SCRIPT,
                "--profile",
                PROFILE,
                "--results",
                self.results,
                "--config",
                self.config,
            ],
            capture_output=True,
            text=True,
            check=False,
        )

    def test_survivor_in_later_file_is_not_hidden_by_untested(self):
        self.write_result("a.json", "UNTESTED")
        self.write_result("b.json", "SURVIVED")

        result = self.run_script()

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn("0.0%", result.stdout)
        self.assertIn("mutation score below threshold", result.stderr)

    def test_kill_in_later_file_wins_over_survivor(self):
        self.write_result("a.json", "SURVIVED")
        self.write_result("b.json", "KILLED")

        result = self.run_script()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("100.0%", result.stdout)

    def test_timeout_counts_as_an_effective_kill(self):
        self.write_result("a.json", "SURVIVED")
        self.write_result("b.json", "TIMED_OUT")

        result = self.run_script()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("100.0%", result.stdout)

    def test_package_without_tested_mutations_fails(self):
        self.write_result("a.json", "UNTESTED")

        result = self.run_script()

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn("FAIL (no tested mutations)", result.stdout)
        self.assertIn("no tested mutations", result.stderr)

    def test_class_point_id_with_numeric_suffix_matches(self):
        self.write_config({"org.kgit.core.ObjectId": 0.9})
        self.write_result("a.json", "KILLED", point_id="org.kgit.core.ObjectId_1")

        result = self.run_script()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("100.0%", result.stdout)

    def test_package_prefix_requires_a_boundary(self):
        self.write_config({"org.kgit.core.fs": 0.5})
        self.write_result("a.json", "KILLED", point_id="org.kgit.core.fsFoo.Fake_1")
        self.write_result("b.json", "SURVIVED", point_id="org.kgit.core.fs.Real_1")

        result = self.run_script()

        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn("0.0%", result.stdout)
        self.assertIn("1 tested mutations are outside", result.stderr)

    def test_missing_results_is_an_error(self):
        os.rmdir(self.results)

        result = self.run_script()

        self.assertEqual(2, result.returncode)
        self.assertIn("no mutflow results", result.stderr)


if __name__ == "__main__":
    unittest.main()
