# Melbourne Marketplace v1.0

Approved on 2026-12-25. These are requirements for the rebuild. The previous
requirements and service implementation remain available at `9993a57`.
[Contracts](contracts/README.md) specify the wire format and the
[roadmap](ROADMAP.md) defines the evidence required for release.

## P1. Local exchange

Residents and students in Melbourne can register by email and buy and sell from
one account. Guests can browse public listings. Each listing represents one whole
item or bundle. A buyer may pursue several listings but cannot buy their own.
People arrange handover and any payment privately. The platform has no payment,
refund, escrow, shipping, inventory splitting, chat or dispute workflow.

## P2. Browser journeys

Provide browse, categories, search, detail, drafts and seller management, incoming
and outgoing offers, trades, favorites, notifications, profile, session management
and risk explanations. Show the next actor, deadlines, frozen or closed reasons and
available actions. Refresh stale views and require a fresh decision after conflicts.
After an ambiguous network result, retry the original request with the original
key. Never send restricted fields to a browser that lacks permission.

## P3. Listings and discovery

- Save incomplete drafts. Edit only drafts or offline listings. A material edit
  creates a version. Publication needs a nonblank title and description, a bilingual
  second-level category, appearance, function, a suburb, one or more delivery modes
  and 1 to 9 ready photos owned by the seller. The first image is the cover.
  Explain partial or broken function. Brand, model and original price are optional.
- Offer pickup, public meeting and seller delivery. Record only a suburb. Use
  bilingual title, description and category search, synonyms, price, radius and
  any selected delivery method. Use estimated distances between suburb centers.
  Require an origin for radius or distance. Default to newest for browsing and
  relevance for keywords. Support price in both directions and nearest first.
  Use publication time and unique ID to break ties consistently.
- Publish for 30 days with a reminder three days before expiry. Renew while live.
  Pause the clock and reminder on acceptance. Resume the saved balance from actual
  release. Closing a listing terminates open offers. Relisting never revives them.
  Block edits and withdrawal while occupied. A sold listing is final.
- Protect private images with short-lived signed URLs. Preserve completed versions
  and historical offer cover thumbnails. Retain ordinary replaced full images for
  60 days after replacement and unbound uploads for at least 24 hours. Lock and
  recheck references before deletion. Drafts, current, relistable and completed
  versions take priority. An existing signed URL may last until its own expiry.

## P4. Offers

Fixed prices must match the positive asking price. Negotiated prices must be
positive. Free requests use zero. Only negotiable listings allow bargaining.
One buyer may have one open offer per listing. The waiting party can counter,
the last proposer can update, and a buyer agreeing to a seller's price still
waits for selection. Append a round on each proposal, update or agreement and
reset the 72-hour deadline. Check the observed listing version, offer version
and latest round as applicable. Preserve voluntary messages on their round and
warn that disclosure persists. Default to 200 Unicode code points.

Only the seller selects a buyer. Accept only the latest eligible round waiting
for the seller. Freeze other waiting offers while keeping their deadlines running.
Only the buyer can withdraw a frozen offer. Process expirations before closing
remaining offers on sale or withdrawal. A new attempt needs a new offer ID.

## P5. Reservation and handover

| Stage | Action and outcome |
| --- | --- |
| Seller accepts | Pin the listing version, round and price. Buyer has 12 hours to confirm or decline. Remind with two hours left. Seller may cancel. Decline and expiry release only this reservation. |
| Buyer confirms | Exchange authorized contacts. Remind both on confirmation and on days 3 and 7 while neither has reported completion. Keep the reservation until explicit action. Either may cancel with confirmation and reason. |
| First completion report | Disable cancellation. Notify the other participant immediately and with 24 hours left. After seven days without the second report, close as unconfirmed, take offline and revoke access. Seller may verify and relist or manually mark sold. |
| Second completion report | Mark sold and close remaining offers. Retain contact access for seven days starting at mutual completion. A manual sale never counts as mutual completion. |

Separate reservation confirmation from completion. For paid goods, the buyer
confirms receipt and payment and the seller confirms delivery and receipt of funds.
For free goods confirm receipt or delivery only. Warn that a report is irrevocable
and ends cancellation for both parties. Explain cancellation consequences before
submission. A repeat cannot reset a deadline. The deadline itself is too late.

## P6. Privacy, risk and notifications

Only live and unexpired listings appear in public results. A favorite confers no
access and repeated additions or removals are safe. During reservation the seller
and selected buyer can view the item. Other ordinary favorites receive status only.

**Working assumption for AC28.** An unselected buyer needs an unexpired frozen
offer on the current content version to see reserved details and obtain new image
signatures. Withdrawal, expiry or an earlier version leaves only that buyer's
original title, price, condition, cover thumbnail and negotiation history.
After sale only the seller and winning buyer retain the full sale version.

Seller selects one or more channels on acceptance and buyer on confirmation.
Allow WeChat, phone, WhatsApp and email. Never share a login email automatically.
Read current values by trade and channel only after confirmation. Removing a
channel hides it. Re-adding restores it only under a still-valid grant and never
extends expiry. Preserve at least one effective channel per active commitment.
Revoke on cancellation or abnormal closure.

Count a voluntary cancellation once against the initiator after seller acceptance
or buyer confirmation respectively. Exclude timeouts, withdrawal and rejection.
Flag the sixth in a rolling 30-day window and clear at five or fewer. Show counts,
reasons and recovery criteria to the owner. Show only a factual indicator to the
counterparty. Never block or demote the user for this flag.

Deliver all [25 notification categories](testing/v1-notifications.md) in-app. Sixteen also qualify for email to the
account address. Only initial offers and counteroffers may be batched. Deduplicate
by recipient and business node. Retain first read time, check current authorization
on deep links and suppress stale reminders. Mail failures cannot undo a trade.

## P7 and P8. Acceptance

Use the [release gates](ROADMAP.md) for the 34 scenarios and nine experiments.
Treat 100,000 registered accounts, 30,000 monthly active users, 10,000 daily
active users and 5,000 additional daily guests as capacity assumptions. Model up
to 30,000 active users on a peak day. A normal day includes 455,000 reads and
7,330 writes, totaling 462,330 core API requests excluding images, static
resources and internal jobs. The long-term availability target
is 99.5%. Short load tests cannot establish long-term availability.
