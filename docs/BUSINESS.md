# Sentinel business workflows

Sentinel lets staff review shipment progress and request a buyer update. **An administrator or operator decides when to send the update.** Sentinel prepares a draft, submits a templated SMS and records how far the request progressed. The local demo uses a simulated SMS provider.

Consider order `OMT-TMS-SEED-0005`. Its parcel is delayed at a sorting hub and its promised delivery window has passed. An operator can request a buyer update. Even if the SMS provider accepts the message, the parcel is still delayed and the delivery commitment is still marked as missed.

[Roles](#1-who-can-do-what) · [Sign-in](#2-sign-in-and-confirm-your-role) · [Order review](#3-review-a-shipment) · [Buyer updates](#4-request-a-buyer-update) · [Outcomes](#5-interpret-the-result) · [Scope](#6-where-the-workflow-ends)

## 1. Who can do what

The signed-in user's role determines which orders appear and whether they can request a notification. A buyer is the intended recipient of the update. Buyers do not need a Sentinel account for this workflow.

| Role | Demo user | Orders visible | Can request a buyer update? |
|---|---|---|---|
| Administrator (`ADMIN`) | 张伟 | All orders | Yes |
| Operations (`OPERATOR`) | 刘洋 | All orders | Yes |
| Customer service (`CUSTOMER_SERVICE`) | 王芳 | All orders | No |
| Merchant (`MERCHANT`) | 陈浩 | Orders linked to merchants owned by this username | No |
| Finance (`FINANCE`) | 赵敏 | All orders | No |

The same visibility rules apply to the order count and every page of results. If customer service identifies a shipment that needs a buyer update, an administrator or operator must initiate it. Sentinel does not create an assignment for that handoff.

### Compare two accounts

The [seed data](../services/logistics-service/src/main/resources/db/migration/V1__baseline.sql) contains 42 orders, including completed shipments and orders without a merchant assignment. The [merchant mapping](../services/logistics-service/src/main/resources/db/migration/V2__owner_username.sql) links 陈浩 to merchant 1. On a fresh database, these two accounts see different results.

| Order | Recorded position | 刘洋 · Operations | 陈浩 · Merchant |
|---|---|---|---|
| `OMT-TMS-SEED-0002` | In transit, on schedule | Visible | Visible, merchant 1 |
| `OMT-TMS-SEED-0005` | Hub delay, delivery window missed | Visible | Hidden, merchant 2 |
| `OMT-SEED-0008` | In transit, timing unassessed | Visible | Hidden, no merchant assignment |
| **Total across all pages** | | **42 orders** | **3 orders** |

A new merchant account may see an empty list. Registration creates a user. Orders appear once the username matches the owner of a merchant with linked orders.

## 2. Sign in and confirm your role

For a local walkthrough, use a [demo account](../README.md#local-demo-accounts) and the [gateway examples](../README.md#try-the-api). The current Vue client calls different order and notification paths, so the steps below describe the operations available through the gateway.

| Task | How it works |
|---|---|
| Sign in with a password | An enabled account signs in with a username and password. The response identifies the user and their role. |
| Sign in with a phone | An enabled user requests a one-time code for their registered number and submits it to sign in. |
| Register | An unused phone number, a valid code and a password create an account. The phone number becomes the username. The default role is `MERCHANT`. Sign in separately afterwards. |
| Reset a password | Request a code for an existing enabled account, then submit the code and a new password. |
| Check or end the session | The current-user operation returns the signed-in identity. Signing out ends the current session. |

By default, a session lasts two hours, or seven days with **Remember me**. A verification code lasts five minutes and can be used once. Requests for a new code are normally limited to one per phone number per minute.

**Local demo limitation.** Verification texts go to the simulator and the send response omits the code. Use password sign-in to walk through the order and notification flow without a live SMS provider.

## 3. Review a shipment

The [order list](../services/logistics-service/src/main/java/com/aroura/logistics/web/OrderController.java) at `GET /api/logistics/orders` shows the order number, merchant ID, current shipment stage, delivery commitment status, buyer phone and destination region. Results run from highest to lowest order ID. The default page size is 20, with a permitted range of 1 to 200.

To find the examples on a fresh database, sign in as an administrator or operator. With `page=1&size=20`, look for the delayed order `OMT-TMS-SEED-0005`. With `page=2&size=20`, look for `OMT-SEED-0008`, the order used in the [README notification example](../README.md#try-the-api).

### Read the stage and the delivery commitment separately

The [shipment stage](../sentinel-logistics/src/main/java/com/aroura/sentinel/logistics/enums/LogisticsNode.java) describes the last recorded position or event. These labels help interpret the order list.

| Part of the journey | Recorded stages |
|---|---|
| Order and pickup | `CREATED` → `WAREHOUSE_OUT` → `DOMESTIC_PICKED` |
| Sorting and transport | `EXPORT_CUSTOMS` → `IN_TRANSIT` → `IMPORT_CUSTOMS` |
| Final delivery | `LAST_MILE` → `DELIVERED` |
| Exceptions | `CUSTOMS_DELAY` for a hub delay, `DELIVERY_FAILED` for a failed delivery attempt, `LOST` for a missing parcel, `RETURNED` for a return |

The domestic demo uses `EXPORT_CUSTOMS` for intermediate sorting and `IMPORT_CUSTOMS` for arrival at the destination hub. These legacy labels do not imply an international shipment.

The [service-level agreement (SLA) status](../sentinel-logistics/src/main/java/com/aroura/sentinel/logistics/enums/SlaStatus.java) answers a different question. Is the shipment on schedule (`NORMAL`), at risk (`RISK`), overdue (`BREACHED`) or still unassessed (`NA`)?

The list displays stored values. Opening it does not recalculate the SLA, start an exception review or send a message. For example, an operator can see `CUSTOMS_DELAY` with `NA` on `OMT-SEED-0007` and the same stage with `BREACHED` on `OMT-TMS-SEED-0005`.

## 4. Request a buyer update

```mermaid
flowchart TD
    A["Review order and delivery status"] --> B{"Buyer update needed?"}
    B -->|No| C["Finish review"]
    B -->|Yes| D["Administrator or operator requests an update"]
    D --> E{"Recent matching request?"}
    E -->|Yes| F["Skip duplicate"]
    E -->|No| G["Save a draft and check the buyer contact"]
    G --> H{"Dispatch enabled, template ID set and recipient available?"}
    H -->|No| I["SKIPPED"]
    H -->|Yes| J["Submit the SMS template"]
    J -->|Accepted| K["SENT"]
    J -->|Submission failed| L["FAILED"]
    K -->|Channel accepted| M["DISPATCHED"]
    K -->|Channel rejected| L
    J -->|Early channel acceptance| M
    J -->|Early channel rejection| L
```

For the delayed order, an operator can call [POST /api/logistics/notify/send](../services/logistics-service/src/main/java/com/aroura/logistics/web/NotifyController.java) with `orderNo=OMT-TMS-SEED-0005`, `node=CUSTOMS_DELAY`, `role=buyer` and `channel=sms`. Here, `role=buyer` describes the intended recipient. The signed-in operator still authorizes the request.

1. **Confirm the stage.** The request defaults to the order's current stage when omitted. Sending a message leaves the order unchanged.
2. **Check the recipient.** This operation sends buyer SMS. A missing or invalid buyer phone number produces `SKIPPED`.
3. **Check for an earlier request.** A matching order, stage and recipient role with a `PENDING`, `SENT` or `DISPATCHED` record in the previous 24 hours normally suppresses a new request. A suppressed request returns `duplicate: true`.
4. **Read the submission result.** The response contains a snapshot of the notification. A later channel response can change the saved status after the operator receives that snapshot.

### What does the buyer message say?

The [notification service](../services/logistics-service/src/main/java/com/aroura/logistics/service/LogisticsNotifyService.java) saves a draft based on the supplied stage and buyer language. When model generation fails, a default draft allows submission to continue. An unavailable drafting service also has a fallback.

The SMS uses a separately configured template. The default request supplies only the order number as a template variable. A draft describing the delay in the buyer's language therefore gives no assurance that the SMS contains that explanation, a revised arrival date or a promise of compensation. The demo sends no text to a real handset.

## 5. Interpret the result

| Result | What it establishes | What to do next |
|---|---|---|
| `PENDING` | Initial submission or a retry is underway. | Allow recovery to handle stalled submissions. The defaults are ten minutes for initial submission and a 60-second lease for retries. |
| `SENT` | The message service accepted the request. The channel outcome is still unconfirmed. | Check for a later receipt before considering another request. |
| `DISPATCHED` | The SMS channel accepted the request. | Report channel acceptance. Receipt by the buyer remains unknown. |
| `FAILED` | Submission failed, the channel refused the message or an unfinished request entered recovery. | Check whether another attempt is scheduled. Investigate the recorded error once automatic attempts stop. |
| `SKIPPED` | Dispatch was disabled, the template ID was invalid or no recipient was available. | Resolve the reason before requesting a new notification. There is no automatic retry. |

**A missing receipt differs from a failed submission.** Eligible failures receive progressively longer waits between attempts. By default, automatic recovery stops after five counted failures. A missing callback can leave a record at `SENT` indefinitely. That status alone does not trigger another attempt.

Administrators and operators can use the returned `notificationId` to check the latest status at `GET /api/logistics/notify/records/{id}`. Each retry gets a new dispatch ID so a late response from a previous attempt cannot change its result. See [Investigating one notification](ARCHITECTURE.md#73-investigating-one-notification) for details.

## 6. Where the workflow ends

The current [gateway routes](../gateway/src/main/resources/application.yml) cover account access, order listing and notification requests. The repository also contains screens, sample records and domain logic for a wider logistics product.

| Business question | Current boundary |
|---|---|
| Will a stalled parcel automatically trigger intervention? | The deployed logistics service excludes the scheduled anomaly scan. A delay or missed SLA alone starts no notification or work order. |
| Can staff correct the shipment, assign liability or settle a claim here? | The public workflow provides no order update, work-order processing, compensation, returns or billing operation. |
| Can AI decide how to resolve the exception? | The deployed agent prepares drafts. Diagnosis, triage, routing and arrival estimates are outside this workflow. |
| Can the team measure successful delivery to buyers? | Channel acceptance and recorded failures can be inspected. The system has no handset delivery confirmation or read receipt. |

For a technical walkthrough, see the [notification sequence](ARCHITECTURE.md#2-follow-one-notification) and [recovery rules](ARCHITECTURE.md#3-status-and-recovery). The [smoke test](../infra/tools/smoke_closed_loop.sh) checks a simulated submission across three databases. It can pass while the logistics record still reads `SENT`.
