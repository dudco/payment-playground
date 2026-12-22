from unittest import TestCase

from lab import reconcile


class ApprovalChecks(TestCase):
    row = ["buyer-0", "order-1", "PAID", "15000", "APPROVED", "15000", "tx"]
    event = dict(orderId="order-1", result="APPROVED", amount=15000, providerTransactionId="tx")

    def test_confirmed_purchase_matches_once(self):
        reconcile(1, [self.row], [self.event])

    def test_inconsistent_purchase_fails(self):
        for rows, events in [
            ([], [self.event]), ([self.row], []),
            ([self.row, self.row], [self.event]), ([self.row], [self.event, self.event]),
            ([self.row], [dict(self.event, amount=14999)]),
            ([self.row], [dict(self.event, providerTransactionId="other")]),
            ([self.row], [dict(self.event, orderId="other")]),
            ([self.row], [dict(self.event, result="FAILED")]),
            ([self.row[:2] + ["CREATED"] + self.row[3:]], [self.event]),
            ([self.row[:5] + ["15001", "tx"]], [self.event]),
        ]:
            with self.subTest(rows=rows, events=events), self.assertRaises(ValueError):
                reconcile(1, rows, events)
