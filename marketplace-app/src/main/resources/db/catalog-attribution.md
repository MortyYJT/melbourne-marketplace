# Melbourne catalog data

## Attribution

The suburb and distance data derive from geographic boundaries in the
Australian Bureau of Statistics (ABS) [ABS 2021 Census G01 (Beta)](https://www.arcgis.com/home/item.html?id=3889d6136e39448fa16dcd4a8c25c08c),
licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).
See the [source metadata](https://www.arcgis.com/sharing/rest/content/items/3889d6136e39448fa16dcd4a8c25c08c?f=json).
Layers 1, 9 and 10 describe Greater Capital City Statistical Areas, Postal
Areas, and Suburbs and Localities. This application modifies the data as
described below. ABS does not endorse this application.

## Geographic release abs-2021-2gmel-v1

- Include each [2021 locality](https://www.abs.gov.au/statistics/standards/australian-statistical-geography-standard-asgs/edition-3-july-2021-june-2026/non-abs-structures/suburbs-and-localities)
  with at least half of its polygon area inside Greater Melbourne (2GMEL),
  measured in Australian Albers (EPSG:3577). Keep the ABS code and name for
  each of the 572 selected localities.
- Use the projected centroid, substituting an interior representative point
  for the four centroids outside their polygons. Convert to WGS84 and round
  latitude and longitude to six decimal places.
- Select the [postal area](https://www.abs.gov.au/statistics/standards/australian-statistical-geography-standard-asgs/edition-3-july-2021-june-2026/non-abs-structures/postal-areas)
  with the largest overlapping area, breaking ties by numeric code.
  Melbourne (SAL21640) displays 3000 and accepts 3004 as an additional lookup
  for the same locality. These approximations are unsuitable for mail delivery.
- Estimate straight-line distances with the haversine formula on a sphere
  of radius 6,371,008.8 metres. Round to the nearest metre for each ordered
  pair, including zero for the same locality. These are centre estimates
  and give no information about a user's address or travel route.

The V6 migration uses fixed UUIDv5 identifiers in the standard URL namespace.
The input names are `urn:melbourne-marketplace:suburb:<ABS code>` and
`urn:melbourne-marketplace:category:<category code>`. Category release
`categories-v1` uses the product's English and Chinese labels independently
of the geographic source.
