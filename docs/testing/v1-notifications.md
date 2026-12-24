# Notification acceptance matrix

Every row creates one in-app notification per eligible recipient and business
node. Only the first two rows allow email batching. A batch must preserve each
in-app record and cannot cross recipients. Exercise rows with two consumers,
repeated event IDs, distinct event IDs for one action and stale reminder jobs.
Use an isolated mail sink and record unknown provider outcomes separately.

| ID | Event | Recipient | Email |
| --- | --- | --- | --- |
| N01 | Initial offer | Seller | Batch eligible |
| N02 | Counteroffer | Recipient of counteroffer | Batch eligible |
| N03 | Updated offer | Other party | No |
| N04 | Buyer agrees to the seller counteroffer | Seller | Yes |
| N05 | Rejection | Rejected party | No |
| N06 | Withdrawal | Seller | No |
| N07 | Offer expiry | Both | No |
| N08 | Seller acceptance | Buyer | Yes |
| N09 | Two hours before reservation deadline | Pending buyer | Yes |
| N10 | Reservation confirmed | Both | Yes |
| N11 | Reservation declined | Seller | Yes |
| N12 | Reservation expiry | Both | Yes |
| N13 | Voluntary cancellation | Other party | Yes |
| N14 | Day 3 with neither completion reported | Both | No |
| N15 | Day 7 with neither completion reported | Both | Yes |
| N16 | First completion report | Remaining participant | Yes |
| N17 | One day before completion deadline | Remaining participant | Yes |
| N18 | Mutual completion | Both | Yes |
| N19 | Outcome unconfirmed at deadline | Both | Yes |
| N20 | Three days before listing expiry | Seller | Yes |
| N21 | Automatic withdrawal at listing expiry | Seller | No |
| N22 | Offer closed when listing goes offline | Affected buyer | No |
| N23 | Other offer closed on sale | Other affected buyer | No |
| N24 | Frequent cancellation flag activated | Account owner | Yes |
| N25 | Frequent cancellation flag cleared | Account owner | No |

Before dispatch, check whether each reminder still applies. A delayed outcome
event and a reminder have different eligibility rules. Address mail to the login
email independently of any contact grant. Never include private contact values
or negotiation text in a reminder.
