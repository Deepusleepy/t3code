from __future__ import annotations
import tempfile
import unittest
from pathlib import Path

import paired_bench as bench


STREAM = ("wifi-lan", "S11_stream_20kb")
SNAPSHOT = ("wifi-lan", "S3_cold_start_snapshot")


def raw(cell, **edit):
    values = dict.fromkeys(bench.COLS, 0)
    values.update(live=10, probeUs=100, probeSpread=1)
    if cell == STREAM or cell[1].startswith(("S8_", "S9_")):
        values["fp"] = ""
    values.update(edit)
    return "\t".join(["raw", "New", *cell, *map(str, values.values())])


class PairedResults(unittest.TestCase):
    def verdict(self, changes, candidate_offset=0, candidate_tail=()):
        with tempfile.TemporaryDirectory() as directory:
            cells = [(p, s) for p in bench.PROFILES for s in bench.GATED_SCENARIOS] + [STREAM]
            for side in ("old", "new"):
                for attempt in range(1, 4):
                    lines = ["network\thandshake"]
                    for cell in cells:
                        edit = changes.get((side, attempt, cell), {})
                        if edit is not None:
                            lines.append(raw(cell, **edit))
                    if side == "new":
                        lines.extend(candidate_tail)
                    number = attempt if side == "old" else attempt + candidate_offset
                    (Path(directory) / f"sync-{side}-{number}.txt").write_text("\n".join(lines))
            passed, report, _ = bench.evaluate_dir(Path(directory), 1.25, 1.35, 3)
            return passed, report

    def test_complete_run_without_optional_paint_or_unpaced_stream_passes(self):
        passed, report = self.verdict({}, candidate_tail=["network\thandshake"])
        self.assertTrue(passed, report)

    def test_duplicate_row_cannot_erase_a_slowdown(self):
        slow = {("new", i, SNAPSHOT): {"live": 30} for i in range(1, 4)}
        passed, report = self.verdict(slow, candidate_tail=[raw(SNAPSHOT)])
        self.assertFalse(passed)
        self.assertIn("S3_cold_start_snapshot", report)

    def test_later_profile_cannot_change_the_network_model(self):
        passed, report = self.verdict({}, candidate_tail=["network\tno-handshake"])
        self.assertFalse(passed)
        self.assertIn("network", report)

    def test_equal_file_counts_do_not_pair_unrelated_attempts(self):
        passed, report = self.verdict({}, candidate_offset=3)
        self.assertFalse(passed)
        self.assertIn("attempt", report)

    def test_paced_stream_must_have_pairs(self):
        for sides in (("new",), ("old",), ("old", "new")):
            with self.subTest(sides=sides):
                passed, report = self.verdict({(side, i, STREAM): None for side in sides for i in range(1, 4)})
                self.assertFalse(passed)
                self.assertIn("S11_stream_20kb", report)

    def test_missing_time_cannot_hide_a_slowdown_or_pair_different_attempts(self):
        slow = {("new", i, SNAPSHOT): {"live": 30} for i in range(1, 4)}
        self.assertFalse(self.verdict(slow)[0])
        slow["new", 1, SNAPSHOT] = {"live": ""}
        for missing_reference in (False, True):
            with self.subTest(missing_reference=missing_reference):
                if missing_reference:
                    slow = {("new", 1, SNAPSHOT): {"live": ""}, ("old", 2, SNAPSHOT): {"live": ""}}
                passed, report = self.verdict(slow)
                self.assertFalse(passed)
                self.assertIn("S3_cold_start_snapshot live", report)
