import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location('report', Path(__file__).parents[1] / 't5-report.py')
report = importlib.util.module_from_spec(spec)
spec.loader.exec_module(report)

class ReportTests(unittest.TestCase):
    def test_rejections_are_not_correct_throughput_and_latency_starts_at_arrival(self):
        rows = [dict(scheduled_ms=0, dispatch_ms=20, end_ms=100, status=200, valid='true', targeted='false'),
                dict(scheduled_ms=10, dispatch_ms=20, end_ms=110, status=429, valid='false', targeted='false'),
                dict(scheduled_ms=20, dispatch_ms=30, end_ms=320, status=503, valid='false', targeted='false')]
        result = report.summarize(rows, 1)
        self.assertEqual(result['correct'], 1)
        self.assertEqual(result['rejected'], 1)
        self.assertEqual(result['system_errors'], 1)
        self.assertEqual(result['p99_ms'], 300)
        self.assertEqual(result['effective_rps'], 1)
        self.assertAlmostEqual(result['nonhot_success'], 1 / 3)

    def test_unvalidated_http_200_does_not_count_as_correct(self):
        result = report.summarize([dict(scheduled_ms=0, dispatch_ms=0, end_ms=1,
                                       status=200, valid='false', targeted='false')], 1)
        self.assertEqual(result['correct'], 0)
        self.assertEqual(result['incorrect'], 1)

    def test_recovery_ends_after_last_degraded_bucket(self):
        def row(due, ok):
            return dict(scheduled_ms=due, end_ms=due + 1, status=200 if ok else 503,
                        valid='true' if ok else 'false', targeted='false')
        rows = [row(1000, False), row(1500, True), row(2100, False), row(3200, True), row(4100, True)]
        self.assertEqual(report.recovery_ms(rows, 1000, 5000, 1.0), 2000)
        self.assertEqual(report.recovery_ms([row(3200, True)], 1000, 5000, 1.0), 0)

    def test_storm_publishes_are_a_separate_class(self):
        self.assertEqual(report.request_class(dict(kind='publish', targeted='true')), 'storm-publish')
        self.assertEqual(report.request_class(dict(kind='hot-detail', targeted='true')), 'hot-detail')
        self.assertEqual(report.request_class(dict(kind='publish', targeted='false')), 'publish')

    def test_sliding_one_second_admission_peak(self):
        self.assertEqual(report.max_in_window([950, 990, 1000, 1010, 1949, 1950]), 5)


if __name__ == '__main__':
    unittest.main()
