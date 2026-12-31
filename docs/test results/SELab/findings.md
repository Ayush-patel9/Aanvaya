# Findings

## 1. Clearing credentials leaves a privileged report on screen

**Severity** Medium for a shared workstation. Open Reconciliation, enter the disposable admin key, run reconciliation, then click **Clear keys**. Both inputs become empty, but the pass banner, totals, wallet IDs, and prior balances remain visible until another request or navigation replaces the view. A new reconciliation request is rejected without credentials. Clearing the session should also clear data loaded using that session. [After clearing keys](screenshots/extra-supported-dashboard-controls-20.png) · [New request rejected](screenshots/extra-supported-dashboard-controls-21.png)

## 2. A previous wallet balance appears under a newly entered wallet ID

**Severity** Medium for operator accuracy. Create or load a wallet, then replace the lookup field with a different valid wallet ID without clicking **Load wallet**. The field contains the second ID while the metric and JSON still display the first wallet. Hide the old result or label it with its source wallet independently of the editable field. [Mismatched input and result](screenshots/extra-supported-dashboard-controls-26.png)

## 3. Payment actions are available before the required inputs exist

**Severity** Low. Open Payments in a fresh view and click **Confirm** with the payment intent and payer wallet fields empty. The UI sends the request and displays a generic API error. The button should stay disabled until the required values exist, with field-level feedback if submission is attempted. [Blank confirmation](screenshots/extra-supported-dashboard-controls-28.png)

## CI observations

- The default branch's scheduled soak recorded a transfer p95 of 139.775 ms against a 125 ms budget during a parallel test repetition. The dedicated endpoint budget job in that run passed. This is one observed budget failure and is insufficient to distinguish a regression from runner contention. The report leaves the thresholds and scheduled tests intact. [Scheduled run](https://github.com/Jdsb06/SELab_project/actions/runs/52707940392)
- The initial frontend install reported two high and two moderate advisories in transitive dependencies. A lockfile-only update cleared the findings from `npm audit --audit-level=moderate`.

All browser cases used simulated funds, synthetic records, and disposable credentials.
