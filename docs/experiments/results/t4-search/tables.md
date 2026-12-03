# Generated T4 tables

All quantiles were independently checked against raw request samples.
pg-serial is the PG run with max_parallel_workers_per_gather=0 for the baseline role.

| Rows | Run | Samples | P50 ms | P90 ms | P95 ms | P99 ms | Share >= 40 ms | Achieved reads/s | Errors |
|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 10,000 | es | 17,124 | 7.97 | 15.79 | 19.00 | 28.38 | 0.3% | 856.1 | 0 |
| 10,000 | pg | 21,619 | 6.70 | 11.88 | 14.22 | 20.04 | 0.0% | 1080.5 | 0 |
| 10,000 | pg-serial | 23,039 | 6.34 | 10.87 | 13.06 | 18.60 | 0.0% | 1151.7 | 0 |
| 100,000 | es | 24,531 | 6.16 | 9.31 | 10.48 | 13.56 | 0.0% | 1226.2 | 0 |
| 100,000 | pg | 3,787 | 26.03 | 94.32 | 104.61 | 129.95 | 34.2% | 189.0 | 0 |
| 100,000 | pg-serial | 3,870 | 25.00 | 90.26 | 94.11 | 132.63 | 33.3% | 193.2 | 0 |
| 1,000,000 | es | 11,553 | 12.58 | 23.12 | 26.05 | 31.58 | 0.1% | 577.2 | 0 |
| 1,000,000 | pg | 278 | 163.65 | 1572.61 | 1854.46 | 2057.82 | 77.0% | 13.4 | 0 |
| 1,000,000 | pg-serial | 168 | 100.90 | 3221.63 | 3312.96 | 3481.39 | 58.3% | 7.5 | 0 |

| Rows | Run | Query in mixed load | P50 ms | P90 ms | P95 ms | P99 ms |
|---:|---|---|---:|---:|---:|---:|
| 10,000 | es | filters-newest | 7.69 | 15.27 | 18.34 | 27.69 |
| 10,000 | es | geo-distance | 8.07 | 15.88 | 19.08 | 29.33 |
| 10,000 | es | text-newest | 8.13 | 16.14 | 19.47 | 27.92 |
| 10,000 | pg | filters-newest | 5.65 | 9.87 | 11.72 | 15.80 |
| 10,000 | pg | geo-distance | 7.69 | 13.65 | 16.36 | 22.31 |
| 10,000 | pg | text-newest | 6.71 | 11.59 | 13.87 | 19.49 |
| 10,000 | pg-serial | filters-newest | 5.36 | 9.25 | 10.88 | 14.62 |
| 10,000 | pg-serial | geo-distance | 7.22 | 12.24 | 14.92 | 20.59 |
| 10,000 | pg-serial | text-newest | 6.42 | 10.79 | 13.07 | 18.36 |
| 100,000 | es | filters-newest | 5.78 | 8.75 | 9.84 | 12.78 |
| 100,000 | es | geo-distance | 6.56 | 9.80 | 11.00 | 13.90 |
| 100,000 | es | text-newest | 6.14 | 9.27 | 10.45 | 13.59 |
| 100,000 | pg | filters-newest | 26.02 | 34.35 | 37.94 | 45.08 |
| 100,000 | pg | geo-distance | 89.72 | 111.53 | 118.01 | 139.97 |
| 100,000 | pg | text-newest | 9.73 | 14.86 | 16.41 | 20.99 |
| 100,000 | pg-serial | filters-newest | 25.00 | 31.29 | 33.02 | 36.37 |
| 100,000 | pg-serial | geo-distance | 87.00 | 96.52 | 115.17 | 143.85 |
| 100,000 | pg-serial | text-newest | 9.42 | 13.51 | 14.99 | 18.13 |
| 1,000,000 | es | filters-newest | 9.69 | 15.22 | 16.93 | 20.85 |
| 1,000,000 | es | geo-distance | 20.37 | 27.45 | 29.79 | 34.61 |
| 1,000,000 | es | text-newest | 10.20 | 15.93 | 17.97 | 22.57 |
| 1,000,000 | pg | filters-newest | 165.45 | 1228.97 | 1520.10 | 2150.41 |
| 1,000,000 | pg | geo-distance | 1126.44 | 1872.22 | 2009.81 | 2260.23 |
| 1,000,000 | pg | text-newest | 32.92 | 47.71 | 53.80 | 56.96 |
| 1,000,000 | pg-serial | filters-newest | 100.90 | 172.08 | 1234.94 | 1401.99 |
| 1,000,000 | pg-serial | geo-distance | 3038.40 | 3390.06 | 3459.12 | 3481.75 |
| 1,000,000 | pg-serial | text-newest | 22.95 | 41.20 | 42.88 | 44.03 |

| Rows | Run | Container | Integrated CPU % (one core=100%) | Throttled periods | Throttled ms |
|---:|---|---|---:|---:|---:|
| 10,000 | es | es | 189.1 | 0 | 0.0 |
| 10,000 | es | pg | 0.7 | 0 | 0.0 |
| 10,000 | pg | es | 1.1 | 0 | 0.0 |
| 10,000 | pg | pg | 192.3 | 0 | 0.0 |
| 10,000 | pg-serial | es | 1.2 | 0 | 0.0 |
| 10,000 | pg-serial | pg | 191.9 | 0 | 0.0 |
| 100,000 | es | es | 177.3 | 0 | 0.0 |
| 100,000 | es | pg | 0.6 | 0 | 0.0 |
| 100,000 | pg | es | 0.9 | 0 | 0.0 |
| 100,000 | pg | pg | 198.5 | 0 | 0.0 |
| 100,000 | pg-serial | es | 0.8 | 0 | 0.0 |
| 100,000 | pg-serial | pg | 198.6 | 0 | 0.0 |
| 1,000,000 | es | es | 195.1 | 0 | 0.0 |
| 1,000,000 | es | pg | 0.7 | 0 | 0.0 |
| 1,000,000 | pg | es | 0.6 | 0 | 0.0 |
| 1,000,000 | pg | pg | 176.7 | 0 | 0.0 |
| 1,000,000 | pg-serial | es | 0.6 | 0 | 0.0 |
| 1,000,000 | pg-serial | pg | 134.9 | 0 | 0.0 |

| Rows | Run | Query | Custom plans | Generic plans | max_parallel_workers_per_gather |
|---:|---|---|---:|---:|---|
| 10,000 | pg | filters-newest | 40 | 7700 | 2 |
| 10,000 | pg | geo-distance | 40 | 7700 | 2 |
| 10,000 | pg | text-newest | 7741 | 0 | 2 |
| 10,000 | pg-serial | filters-newest | 40 | 8413 | 0 |
| 10,000 | pg-serial | geo-distance | 40 | 8412 | 0 |
| 10,000 | pg-serial | text-newest | 8453 | 0 | 0 |
| 100,000 | pg | filters-newest | 40 | 1357 | 2 |
| 100,000 | pg | geo-distance | 40 | 1356 | 2 |
| 100,000 | pg | text-newest | 1398 | 0 | 2 |
| 100,000 | pg-serial | filters-newest | 40 | 1385 | 0 |
| 100,000 | pg-serial | geo-distance | 40 | 1385 | 0 |
| 100,000 | pg-serial | text-newest | 1426 | 0 | 0 |
| 1,000,000 | pg | filters-newest | 38 | 33 | 2 |
| 1,000,000 | pg | geo-distance | 38 | 31 | 2 |
| 1,000,000 | pg | text-newest | 71 | 0 | 2 |
| 1,000,000 | pg-serial | filters-newest | 23 | 5 | 0 |
| 1,000,000 | pg-serial | geo-distance | 26 | 1 | 0 |
| 1,000,000 | pg-serial | text-newest | 27 | 0 | 0 |

| Rows | Backend | Query (single client) | Samples | P50 ms | P95 ms | Max ms |
|---:|---|---|---:|---:|---:|---:|
| 10,000 | pg | text-newest | 60 | 2.02 | 2.67 | 2.95 |
| 10,000 | pg | filters-newest | 60 | 1.04 | 1.65 | 1.79 |
| 10,000 | pg | geo-distance | 60 | 2.79 | 3.52 | 4.15 |
| 10,000 | es | text-newest | 60 | 2.23 | 2.79 | 5.15 |
| 10,000 | es | filters-newest | 60 | 1.67 | 2.32 | 6.50 |
| 10,000 | es | geo-distance | 60 | 1.93 | 2.42 | 2.77 |
| 100,000 | pg | text-newest | 60 | 2.68 | 2.93 | 3.12 |
| 100,000 | pg | filters-newest | 60 | 7.01 | 7.46 | 7.63 |
| 100,000 | pg | geo-distance | 60 | 20.80 | 22.31 | 25.29 |
| 100,000 | es | text-newest | 60 | 2.79 | 3.29 | 3.62 |
| 100,000 | es | filters-newest | 60 | 2.03 | 2.80 | 4.09 |
| 100,000 | es | geo-distance | 60 | 3.35 | 4.02 | 5.09 |
| 1,000,000 | pg | text-newest | 60 | 7.66 | 8.16 | 18.36 |
| 1,000,000 | pg | filters-newest | 60 | 109.18 | 130.24 | 140.81 |
| 1,000,000 | pg | geo-distance | 60 | 2471.03 | 2916.84 | 2972.34 |
| 1,000,000 | es | text-newest | 60 | 2.73 | 3.46 | 9.81 |
| 1,000,000 | es | filters-newest | 60 | 1.94 | 2.28 | 2.48 |
| 1,000,000 | es | geo-distance | 60 | 7.84 | 8.71 | 9.18 |

| Rows | Query | Plan | Execution ms | Planning ms | Workers launched | Scan nodes |
|---:|---|---|---:|---:|---:|---|
| 10,000 | text-newest | custom | 2.50 | 0.20 | 0 | Index Scan listings_public_newest; Seq Scan |
| 10,000 | text-newest | generic | 5.12 | 0.01 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 10,000 | text-newest | customSerial | 2.53 | 0.22 | 0 | Index Scan listings_public_newest; Seq Scan |
| 10,000 | filters-newest | custom | 5.73 | 0.34 | 0 | Index Scan listings_public_newest; Seq Scan |
| 10,000 | filters-newest | generic | 1.15 | 0.01 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 10,000 | filters-newest | customSerial | 3.98 | 0.24 | 0 | Index Scan listings_public_newest; Seq Scan |
| 10,000 | geo-distance | custom | 3.06 | 0.33 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 10,000 | geo-distance | generic | 4.28 | 0.02 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 10,000 | geo-distance | customSerial | 3.97 | 0.26 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 100,000 | text-newest | custom | 1.84 | 0.17 | 0 | Index Scan listings_public_newest; Seq Scan |
| 100,000 | text-newest | generic | 20.93 | 0.01 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 100,000 | text-newest | customSerial | 1.89 | 0.10 | 0 | Index Scan listings_public_newest; Seq Scan |
| 100,000 | filters-newest | custom | 3.34 | 0.16 | 0 | Index Scan listings_public_newest; Seq Scan |
| 100,000 | filters-newest | generic | 6.33 | 0.01 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 100,000 | filters-newest | customSerial | 3.27 | 0.17 | 0 | Index Scan listings_public_newest; Seq Scan |
| 100,000 | geo-distance | custom | 18.78 | 0.20 | 2 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 100,000 | geo-distance | generic | 20.70 | 0.02 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 100,000 | geo-distance | customSerial | 29.30 | 0.18 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 1,000,000 | text-newest | custom | 6.88 | 0.13 | 0 | Index Scan listings_public_newest; Seq Scan |
| 1,000,000 | text-newest | generic | 430.84 | 0.01 | 2 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 1,000,000 | text-newest | customSerial | 7.04 | 0.13 | 0 | Index Scan listings_public_newest; Seq Scan |
| 1,000,000 | filters-newest | custom | 11.08 | 0.16 | 0 | Index Scan listings_public_newest; Seq Scan |
| 1,000,000 | filters-newest | generic | 114.38 | 0.01 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 1,000,000 | filters-newest | customSerial | 11.78 | 0.14 | 0 | Index Scan listings_public_newest; Seq Scan |
| 1,000,000 | geo-distance | custom | 313.70 | 0.23 | 2 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 1,000,000 | geo-distance | generic | 2272.74 | 0.02 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 1,000,000 | geo-distance | customSerial | 1385.36 | 0.26 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |

| Rows | Run | RSS sum peak MiB | PSS peak MiB | Samples |
|---:|---|---:|---:|---:|
| 10,000 | es | 1013.4 | 990.4 | 3 |
| 10,000 | pg | 434.4 | 82.9 | 4 |
| 10,000 | pg-serial | 434.9 | 82.1 | 3 |
| 100,000 | es | 1050.6 | 1027.6 | 3 |
| 100,000 | pg | 1035.3 | 177.5 | 3 |
| 100,000 | pg-serial | 1030.7 | 160.2 | 3 |
| 1,000,000 | es | 1059.9 | 1036.9 | 4 |
| 1,000,000 | pg | 2715.9 | 306.0 | 3 |
| 1,000,000 | pg-serial | 2165.4 | 408.7 | 4 |

| Rows | PG total MiB | PG indexes MiB | PG GIN MiB | ES store MiB |
|---:|---:|---:|---:|---:|
| 10,000 | 12.56 | 7.11 | 4.20 | 1.99 |
| 100,000 | 86.86 | 37.58 | 13.63 | 18.45 |
| 1,000,000 | 828.63 | 341.10 | 102.87 | 175.36 |

| Rows | Visibility samples | P50 ms | P95 ms | P99 ms | Max ms |
|---:|---:|---:|---:|---:|---:|
| 10,000 | 60 | 725.89 | 1103.04 | 1123.95 | 1123.95 |
| 100,000 | 60 | 710.11 | 1052.94 | 1098.98 | 1098.98 |
| 1,000,000 | 60 | 603.36 | 1097.12 | 1195.49 | 1195.49 |

| Fault | Recovery/check window ms | Missing | Extra | Changed |
|---|---:|---:|---:|---:|
| archive | 20079.2 | 0 | 0 | 0 |
| duplicate-out-of-order | 9908.0 | 0 | 0 | 0 |
| kill-backlog | 10806.8 | 0 | 0 | 0 |
| partial-429 | 8889.0 | 0 | 0 | 0 |
| partial-503 | 8674.4 | 0 | 0 | 0 |
| rebuild | 10029.7 | 0 | 0 | 0 |

| Rebuild committed writes | After snapshot LSN | Writer s | Writes/s | SHARE lock ms |
|---:|---:|---:|---:|---:|
| 43 | 40 | 3.0 | 14.3 | 636 |
