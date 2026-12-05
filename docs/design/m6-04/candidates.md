# M6-04 candidates: hero copy and mark

**Decided (owner, 2026-12-06):** mark **B (price tag)**; hero copy: the first three were rejected as
sounding generated, the owner chose the "deal rules" direction and then **C1**:
同城二手，当面交易 ｜ 本地自取 · 钱款直接付给卖家 · 本站不收任何费用
(Local second-hand, in person ｜ Pick up locally · Pay the seller directly · No fees, ever).
The other directions offered were name + one line, a plain "for sale" heading with a count, and
buy/sell entry buttons. C variants: `copy-c1|c2|c3-*.png`.

## First round (rejected)

The owner picks one hero text and one mark; the two choices are independent (the screenshots pair
copy n with mark n only to show three texts in one set).

## Hero copy

The hero is one heading and one line. On phones (≤ 40 rem) only the heading shows, so it has to stand
alone. Rules: say what the site is and how a deal works, in plain words, no slogan.

| # | 中文 | English |
|---|---|---|
| 1 | **墨尔本本地的二手买卖。**<br>看看附近的人在卖什么。出个价，卖家同意后约个地方见面，当面看货，钱直接付给卖家。 | **Second-hand, bought and sold around Melbourne.**<br>See what people nearby are selling. Make an offer; once the seller agrees, meet up, check the item and pay them directly. |
| 2 | **家具、自行车、书，都是附近的人在卖。**<br>按区域、成色和价格筛选。出价后等卖家回复，再约时间地点当面交接。网站不经手钱款。 | **Furniture, bikes and books from people near you.**<br>Filter by suburb, condition and price. Make an offer, wait for the seller's reply, then meet to hand it over. The site never handles money. |
| 3 | **在墨尔本，买卖用过的东西。**<br>不寄快递，不付运费。出个价，卖家同意后约在附近见面交接。 | **Buy and sell used things in Melbourne.**<br>No couriers, no shipping fees. Make an offer and meet nearby once the seller agrees. |

## Mark

All three are one flat shape in the text colour (`currentColor` in the header; the favicon switches
between the light and dark ink with `prefers-color-scheme`), transparent background, 24-unit grid.

| # | File | Idea | 16 px |
|---|---|---|---|
| A | `icons/a-arches.svg` | Two arches: an arcade or market stall front, and an M. | Reads as "m"; strokes stay 2 px. |
| B | `icons/b-tag.svg` | A price tag with a hole. | Clearest at 16 px, but the most generic. |
| C | `icons/c-handover.svg` | Two half discs offset: one thing passing from one person to another. | Distinct silhouette; the 2 px gap stays open. |

Screenshots (`docs/design/m6-04/`): `header-<mark>-<width>-<theme>.png` for marks a, b, c at 1440 and
390 px in light and dark, and `favicon-zoom.png` (each favicon at its real 16 and 32 px on a light and a
dark tab strip, enlarged 8× without smoothing).
