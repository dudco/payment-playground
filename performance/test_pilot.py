import unittest

from pilot import cpu_samples, failures


class BaselineTest(unittest.TestCase):
    def setUp(self):
        self.ok = dict(target=10, seconds=180, started=1800, completed=1800, rate=10,
                       p95=500, error_rate=0, drops=0, timeouts=0, audit=True, exit_code=0)

    def test_limits(self):
        self.assertEqual(failures(self.ok), [])
        for key, value in dict(p95=501, error_rate=.001, drops=1, timeouts=1, started=1798,
                               completed=1799, rate=9.89, audit=False, exit_code=1).items():
            with self.subTest(key=key):
                self.assertTrue(failures(dict(self.ok, **{key: value})))

    def test_cpu_with_docker_terminal_controls(self):
        self.assertEqual(cpu_samples("\033[H2.21%\n\033[H2.21% \033[K\n\033[J\033[H11.00%\n"), [2.21, 11.0])
        with self.assertRaises(ValueError):
            cpu_samples("")
