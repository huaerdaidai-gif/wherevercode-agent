"""Tests for the pure standard-library exponential backoff helper."""

from __future__ import annotations

import random
import unittest

from backoff import delay_schedule, next_delay


class BackoffTest(unittest.TestCase):
    def test_no_jitter_exact_sequence_and_cap(self):
        self.assertEqual(
            [next_delay(a) for a in range(4)],
            [1.0, 2.0, 4.0, 8.0],
        )
        self.assertEqual(next_delay(6), 60.0)
        self.assertEqual(next_delay(100), 60.0)

    def test_invalid_arguments_raise_value_error(self):
        with self.assertRaises(ValueError):
            next_delay(-1)
        with self.assertRaises(ValueError):
            next_delay(0, base=0)
        with self.assertRaises(ValueError):
            next_delay(0, cap=0)

    def test_jitter_stays_within_bounds_with_seeded_rng(self):
        rng = random.Random(12345)
        for attempt in (0, 1, 2, 3, 7):
            base_value = min(60.0, 1.0 * 2.0 ** attempt)
            result = next_delay(attempt, jitter=0.5, rng=rng)
            self.assertGreaterEqual(result, base_value * (1.0 - 0.5))
            self.assertLessEqual(result, base_value * (1.0 + 0.5))

    def test_delay_schedule_length_and_monotonic(self):
        self.assertEqual(delay_schedule(0), [])
        schedule = delay_schedule(8)
        self.assertEqual(len(schedule), 8)
        for prev, curr in zip(schedule, schedule[1:]):
            self.assertLessEqual(prev, curr)

    def test_delay_schedule_negative_raises(self):
        with self.assertRaises(ValueError):
            delay_schedule(-1)


if __name__ == "__main__":
    unittest.main()
