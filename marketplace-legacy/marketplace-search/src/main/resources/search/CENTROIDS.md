# Pinned Melbourne suburb centroids v1

Source: Australian Bureau of Statistics, ASGS Edition 3 (2021), Suburbs and
Localities, Victoria. ABS data attribution: Creative Commons Attribution 4.0;
https://www.abs.gov.au/website-privacy-copyright-and-disclaimer#copyright
Service catalog: https://www.abs.gov.au/statistics/standards/australian-statistical-geography-standard-asgs/edition-3-july-2021-june-2026/access-and-downloads/data-services-and-apis

Retrieved 2026-12-02. The adjacent source JSON pins the six returned boundaries.
Query (URL-encode parameters):
https://geo.abs.gov.au/arcgis/rest/services/ASGS2021/SAL/MapServer/0/query?where=state_code_2021%3D%272%27+AND+sal_name_2021+IN+%28%27Carlton+%28Vic.%29%27%2C%27Fitzroy+%28Vic.%29%27%2C%27Richmond+%28Vic.%29%27%2C%27Brunswick+%28Vic.%29%27%2C%27Melbourne%27%2C%27Southbank%27%29&outFields=sal_code_2021%2Csal_name_2021&returnGeometry=true&outSR=3857&maxAllowableOffset=10&geometryPrecision=1&f=json

Source SHA256: 7eb56912f2c91a06b844307890a2b269f0532a92ad6be1f26a044e9fe1544f18

Derivation: signed shoelace area-weighted centroid over all polygon rings in
EPSG:3857 (holes keep their ring orientation), then inverse Web Mercator to
WGS84. Boundaries are generalized to 10m and points rounded to 0.001 degrees.
These are approximate area centroids, not seller coordinates, addresses or
precise distances. Names drop the source's ` (Vic.)` suffix; lookup is case
insensitive. Unknown suburbs have no location and are excluded from geo queries.
Runtime never calls ABS or geocodes user text.
