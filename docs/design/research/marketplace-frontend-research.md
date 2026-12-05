# Marketplace front-end research (M6-04)

Short desk study of mature second-hand and commerce products, done to steer the M6-04 polish pass
(hero copy, icon, motion, sample photos). Observations come from the public sites and apps and the
linked articles; where a source is a third-party write-up it is marked as such. Nothing here is copied:
the goal is patterns, not look-alikes.

## Platforms

**Vinted** — <https://www.vinted.co.uk/help/375-uploading-step-by-step>
- Photos are the first step of selling; title, category, condition and price follow on one screen.
- Home is the feed: almost no hero, the grid starts within the first screen.
- A student critique notes required fields are only revealed on submit — show what is required up front
  (<https://ixd.prattsi.org/2026/09/design-critique-vinted-mobile-app/>, third party).

**Mercari** — <https://www.mercari.com/help_center/article/451>
- "The first photo matters most": it is the card image, so the sell form treats photo 1 as the cover.
- Selling starts with a photo and a category, then the rest is filled in
  (<https://about.mercari.com/en/press/news/articles/20240910_aisupport>).
- Plain seller guidance in-product (<https://blog.mercari.com/us/5-photography-tips-for-making-more-sales>).

**Depop** — <https://further.group/work/depop>
- Identity built on shop signage and the community's own voice; copy is short and specific, not corporate
  (Design Week on the 2017 rebrand: <https://www.designweek.co.uk/issues/24-30-july-2017/online-shop-depop-rebrands-take-fck-attitude/>).
- Square, photo-only grid tiles; the price sits under the photo, nothing over it.

**Carousell** — <https://kyoto.synaps.media/carousell-location> (designer case study)
- Location is a first-class filter for a local classifieds product; the picker is designed, not a raw list.
- One detail-page template that flexes across very different categories
  (<https://kyoto.synaps.media/carousell-vertical>).

**Facebook Marketplace** — <https://about.fb.com/news/2025/11/facebook-marketplace-gets-a-glow-up/>
- Tiles are photo, price, title, suburb: price is the first text line because it is what people scan.
- Messaging prompts ("is this still available?") lower the cost of the first contact.

**Gumtree (AU)** — <https://www.lifehacker.com.au/2017/07/gumtree-just-had-a-shiny-new-makeover/>
- 2017 rebrand: a simple, flat mark that works at icon size; local Australian framing in copy.
- Search-and-category first home page; ads crowd the grid (<https://mumbrella.com.au/new-look-gumtree-homepage-adds-more-ad-space-289783>) — a mistake to avoid.

**eBay (Playbook)** — <https://playbook.ebay.com/foundations/motion/using-motion-in-product>
- Motion is used "intentionally" for the highest-priority information, not for excitement.
- "Volume of motion": baseline OS-like transitions everywhere, expressive motion rarely
  (<https://playbook.ebay.com/foundations/motion/volume-of-motion>); named duration/easing tokens
  (<https://playbook.ebay.com/design-system/tokens/motion-tokens>).
- A documented card component with fixed image ratio and text slots (<https://playbook.ebay.com/design-system/components/card>).

**Etsy** — <https://help.etsy.com/hc/articles/115015663347>
- Strict photo guidance (size, ratio, first photo as thumbnail) keeps the grid even without editorial work.
- Favourite heart on the card corner; hover swaps nothing else, so the grid stays calm.

**闲鱼 Xianyu** — <https://www.woshipm.com/pd/3853574.html> (third-party UX analysis)
- Dense two-column feed on phones with photo, title, price and the seller's area.
- A 2019 change that turned a goods feed into a post feed drew user anger
  (<https://www.36kr.com/p/1723337097217>): keep the goods (photo + price) as the unit.

**Airbnb** — <https://www.designweek.co.uk/issues/july-2014/designstudio-creates-symbol-of-belonging-for-airbnb-rebrand/>
- The Bélo was briefed as a mark "anyone can draw": one continuous geometric line, legible tiny.
- Cards have no border or shadow; depth comes from the photo, with large rounded corners.
- Motion connects a source and a destination with shared identifiers
  (<https://medium.com/airbnb-engineering/animations-bringing-the-host-passport-to-life-on-ios-72856aea68a7>);
  the web equivalent is the View Transitions API (<https://developer.chrome.com/docs/web-platform/view-transitions>).

## What applies here (by priority)

1. **Real photos on every card.** Every mature grid is photo-led; placeholders read as "test site".
   Give the 12 listings real, matching photos (photo 1 = cover) and keep the card text to price, title,
   suburb. (Mercari, Etsy, Depop, Facebook)
2. **The grid is the home page.** Keep the one-line hero and make it say concretely what this is
   (Melbourne, second-hand, meet in person) instead of a slogan. (Vinted, Xianyu, Depop voice)
3. **A mark anyone can draw.** One flat geometric glyph in ink, no gradient, readable at 16 px, the same
   in both themes through `currentColor` / a light-dark favicon. (Airbnb, Gumtree)
4. **Quiet, purposeful motion.** Baseline motion everywhere (hover tone, 1 px press, fade/rise on
   arrival, dialog scale), one connected transition between grid and detail, nothing decorative.
   Reduced motion removes it all. (eBay Playbook, Airbnb)
5. **Price first in the card text**, then title, then suburb and age, at a fixed photo ratio. (Facebook, eBay card)
6. **Say what is required before submit** on the sell form and show the photo-1-is-cover rule. (Vinted critique, Mercari)
7. Later (not in M6-04): a nicer suburb picker (Carousell), favourites (Etsy), first-message prompts (Facebook).

The prototype `prototype.html` in this folder shows points 1–5 in one static page.
