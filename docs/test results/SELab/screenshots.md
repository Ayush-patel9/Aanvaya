# Screenshot index

Captured after tested navigation and clicks. Inputs containing credentials are masked.

## dark theme uses readable surfaces without inverting the dashboard

| Step | Action | Evidence |
| --- | --- | --- |
| 1 | page.goto("/app") | [Screenshot](screenshots/dark-theme-uses-readable-surfaces-without-invert-01.png) |
| 2 | page.getByRole("button", { name: "Dark theme" }).click() | [Screenshot](screenshots/dark-theme-uses-readable-surfaces-without-invert-02.png) |

## mobile navigation scrolls without widening the page

| Step | Action | Evidence |
| --- | --- | --- |
| 1 | page.goto("/app") | [Screenshot](screenshots/mobile-navigation-scrolls-without-widening-the-p-01.png) |
| 2 | page.getByRole("link", { name: "Webhooks" }).click() | [Screenshot](screenshots/mobile-navigation-scrolls-without-widening-the-p-02.png) |

## core pages are accessible and create real wallets

| Step | Action | Evidence |
| --- | --- | --- |
| 1 | page.goto("/app") | [Screenshot](screenshots/core-pages-are-accessible-and-create-real-wallet-01.png) |
| 2 | page .getByRole("button", { name: "Create wallet", exact: true }) .click() | [Screenshot](screenshots/core-pages-are-accessible-and-create-real-wallet-02.png) |
| 3 | page.getByRole("link", { name, exact: true }).click() | [Screenshot](screenshots/core-pages-are-accessible-and-create-real-wallet-03.png) |
| 4 | page.getByRole("link", { name, exact: true }).click() | [Screenshot](screenshots/core-pages-are-accessible-and-create-real-wallet-04.png) |
| 5 | page.getByRole("link", { name, exact: true }).click() | [Screenshot](screenshots/core-pages-are-accessible-and-create-real-wallet-05.png) |
| 6 | page.getByRole("link", { name, exact: true }).click() | [Screenshot](screenshots/core-pages-are-accessible-and-create-real-wallet-06.png) |
| 7 | page.getByRole("link", { name, exact: true }).click() | [Screenshot](screenshots/core-pages-are-accessible-and-create-real-wallet-07.png) |
| 8 | page.getByRole("link", { name, exact: true }).click() | [Screenshot](screenshots/core-pages-are-accessible-and-create-real-wallet-08.png) |
| 9 | page.getByRole("link", { name, exact: true }).click() | [Screenshot](screenshots/core-pages-are-accessible-and-create-real-wallet-09.png) |

## real replay, conflict, concurrent demo, reversal rejection and corrupt reconciliation

| Step | Action | Evidence |
| --- | --- | --- |
| 1 | page.goto("/app#Transfers") | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-01.png) |
| 2 | page.getByRole("button", { name: "Transfer", exact: true }).click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-02.png) |
| 3 | page .getByRole("button", { name: "Retry with same key", exact: true }) .click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-03.png) |
| 4 | page .getByRole("button", { name: "Reuse key with changed amount", exact: true, }) .click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-04.png) |
| 5 | page.getByRole("button", { name: "Transfer", exact: true }).click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-05.png) |
| 6 | page .getByRole("button", { name: "Fire 2 concurrent transfers", exact: true, }) .click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-06.png) |
| 7 | page.goto("/app#Ledger") | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-07.png) |
| 8 | page .getByRole("button", { name: "Inspect transaction", exact: true }) .click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-08.png) |
| 9 | page.getByRole("button", { name: "Reverse", exact: true }).click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-09.png) |
| 10 | page .getByRole("button", { name: "Confirm reversal", exact: true }) .click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-10.png) |
| 11 | page .getByRole("button", { name: "Inspect transaction", exact: true }) .click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-11.png) |
| 12 | page.getByRole("button", { name: "Reverse", exact: true }).click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-12.png) |
| 13 | page .getByRole("button", { name: "Confirm reversal", exact: true }) .click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-13.png) |
| 14 | page.goto("/app#Reconciliation") | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-14.png) |
| 15 | page.getByText("Credentials", { exact: true }).click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-15.png) |
| 16 | page .getByRole("button", { name: "Run reconciliation", exact: true }) .click() | [Screenshot](screenshots/real-replay-conflict-concurrent-demo-reversal-re-16.png) |

## 401, Retry-After and server failures never appear as pass

| Step | Action | Evidence |
| --- | --- | --- |
| 1 | page.goto("/app#Reconciliation") | [Screenshot](screenshots/401-retry-after-and-server-failures-never-appear-01.png) |
| 2 | page .getByRole("button", { name: "Run reconciliation", exact: true }) .click() | [Screenshot](screenshots/401-retry-after-and-server-failures-never-appear-02.png) |
| 3 | page .getByRole("button", { name: "Run reconciliation", exact: true }) .click() | [Screenshot](screenshots/401-retry-after-and-server-failures-never-appear-03.png) |
| 4 | page .getByRole("button", { name: "Run reconciliation", exact: true }) .click() | [Screenshot](screenshots/401-retry-after-and-server-failures-never-appear-04.png) |

## simulated payout, running statement and webhook replay use real endpoints

| Step | Action | Evidence |
| --- | --- | --- |
| 1 | page.goto("/app#Payouts") | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-01.png) |
| 2 | page.getByText("Credentials", { exact: true }).click() | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-02.png) |
| 3 | page.getByRole("button", { name: "Request payout" }).click() | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-03.png) |
| 4 | page.getByRole("button", { name: "Retry last payout" }).click() | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-04.png) |
| 5 | page.getByRole("button", { name: "Inspect payout" }).click() | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-05.png) |
| 6 | page.getByRole("link", { name: "Ledger" }).click() | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-06.png) |
| 7 | page.getByRole("button", { name: "Load history" }).click() | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-07.png) |
| 8 | page.getByRole("link", { name: "Webhooks" }).click() | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-08.png) |
| 9 | page.getByRole("button", { name: "Load deliveries" }).click() | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-09.png) |
| 10 | delivery.getByRole("button").click() | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-10.png) |
| 11 | page .getByRole("button", { name: "Replay delivery", exact: true }) .click() | [Screenshot](screenshots/simulated-payout-running-statement-and-webhook-r-11.png) |

## extra supported dashboard controls

| Step | Action | Evidence |
| --- | --- | --- |
| 1 | Keyboard skip to content | [Screenshot](screenshots/extra-supported-dashboard-controls-01.png) |
| 2 | Open credentials | [Screenshot](screenshots/extra-supported-dashboard-controls-02.png) |
| 3 | Payments | [Screenshot](screenshots/extra-supported-dashboard-controls-03.png) |
| 4 | Create | [Screenshot](screenshots/extra-supported-dashboard-controls-04.png) |
| 5 | Inspect | [Screenshot](screenshots/extra-supported-dashboard-controls-05.png) |
| 6 | Confirm | [Screenshot](screenshots/extra-supported-dashboard-controls-06.png) |
| 7 | Capture | [Screenshot](screenshots/extra-supported-dashboard-controls-07.png) |
| 8 | Refund | [Screenshot](screenshots/extra-supported-dashboard-controls-08.png) |
| 9 | Create | [Screenshot](screenshots/extra-supported-dashboard-controls-09.png) |
| 10 | Cancel | [Screenshot](screenshots/extra-supported-dashboard-controls-10.png) |
| 11 | Load merchant | [Screenshot](screenshots/extra-supported-dashboard-controls-11.png) |
| 12 | Webhooks | [Screenshot](screenshots/extra-supported-dashboard-controls-12.png) |
| 13 | Load deliveries | [Screenshot](screenshots/extra-supported-dashboard-controls-13.png) |
| 14 | Select persisted delivery | [Screenshot](screenshots/extra-supported-dashboard-controls-14.png) |
| 15 | Inspect delivery | [Screenshot](screenshots/extra-supported-dashboard-controls-15.png) |
| 16 | Replay delivery | [Screenshot](screenshots/extra-supported-dashboard-controls-16.png) |
| 17 | Start another replay | [Screenshot](screenshots/extra-supported-dashboard-controls-17.png) |
| 18 | Reconciliation | [Screenshot](screenshots/extra-supported-dashboard-controls-18.png) |
| 19 | Run reconciliation | [Screenshot](screenshots/extra-supported-dashboard-controls-19.png) |
| 20 | Clear keys | [Screenshot](screenshots/extra-supported-dashboard-controls-20.png) |
| 21 | Run reconciliation | [Screenshot](screenshots/extra-supported-dashboard-controls-21.png) |
| 22 | Brand shortcut to Wallets | [Screenshot](screenshots/extra-supported-dashboard-controls-22.png) |
| 23 | Choose USD | [Screenshot](screenshots/extra-supported-dashboard-controls-23.png) |
| 24 | Create wallet | [Screenshot](screenshots/extra-supported-dashboard-controls-24.png) |
| 25 | Load wallet | [Screenshot](screenshots/extra-supported-dashboard-controls-25.png) |
| 26 | Wallet input changes while previous wallet result is still shown | [Screenshot](screenshots/extra-supported-dashboard-controls-26.png) |
| 27 | Payments | [Screenshot](screenshots/extra-supported-dashboard-controls-27.png) |
| 28 | Confirm | [Screenshot](screenshots/extra-supported-dashboard-controls-28.png) |

## statement pagination and UTC filters

| Step | Action | Evidence |
| --- | --- | --- |
| 1 | Open statement credentials | [Screenshot](screenshots/statement-pagination-and-utc-filters-01.png) |
| 2 | Load first filtered statement page | [Screenshot](screenshots/statement-pagination-and-utc-filters-02.png) |
| 3 | Load next statement page | [Screenshot](screenshots/statement-pagination-and-utc-filters-03.png) |

## reversal cancel and linked inspection

| Step | Action | Evidence |
| --- | --- | --- |
| 1 | Open admin credentials | [Screenshot](screenshots/reversal-cancel-and-linked-inspection-01.png) |
| 2 | Inspect transaction | [Screenshot](screenshots/reversal-cancel-and-linked-inspection-02.png) |
| 3 | Reverse | [Screenshot](screenshots/reversal-cancel-and-linked-inspection-03.png) |
| 4 | Keep original | [Screenshot](screenshots/reversal-cancel-and-linked-inspection-04.png) |
| 5 | Reverse | [Screenshot](screenshots/reversal-cancel-and-linked-inspection-05.png) |
| 6 | Confirm reversal | [Screenshot](screenshots/reversal-cancel-and-linked-inspection-06.png) |
| 7 | Inspect transaction | [Screenshot](screenshots/reversal-cancel-and-linked-inspection-07.png) |
| 8 | /^Inspect linked/ | [Screenshot](screenshots/reversal-cancel-and-linked-inspection-08.png) |
