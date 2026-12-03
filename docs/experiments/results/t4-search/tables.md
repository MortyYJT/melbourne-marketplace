# Generated T4 tables

All quantiles were independently checked against raw request samples.
pg-serial is the PG run with max_parallel_workers_per_gather=0 for the baseline role.

| Rows | Run | Samples | P50 ms | P90 ms | P95 ms | P99 ms | Share >= 40 ms | Achieved reads/s | Errors |
|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 10,000 | es | 14,272 | 10.08 | 18.18 | 21.44 | 31.25 | 0.3% | 713.5 | 0 |
| 10,000 | pg | 18,541 | 7.45 | 14.93 | 18.21 | 25.19 | 0.0% | 926.7 | 0 |
| 10,000 | pg-serial | 22,889 | 6.35 | 11.09 | 13.38 | 19.00 | 0.0% | 1144.2 | 0 |
| 100,000 | es | 21,879 | 6.82 | 10.72 | 12.23 | 16.01 | 0.0% | 1093.6 | 0 |
| 100,000 | pg | 3,845 | 24.27 | 104.99 | 116.16 | 133.12 | 35.7% | 191.8 | 0 |
| 100,000 | pg-serial | 4,010 | 22.99 | 97.57 | 106.53 | 132.54 | 34.1% | 200.1 | 0 |
| 1,000,000 | es | 9,680 | 14.31 | 29.47 | 33.67 | 42.48 | 1.6% | 483.6 | 0 |
| 1,000,000 | pg | 240 | 209.69 | 1586.47 | 1755.51 | 2595.90 | 87.9% | 11.3 | 0 |
| 1,000,000 | pg-serial | 96 | 61.45 | 5417.76 | 5590.42 | 5674.04 | 58.3% | 4.6 | 0 |

| Rows | Run | Query in mixed load | P50 ms | P90 ms | P95 ms | P99 ms |
|---:|---|---|---:|---:|---:|---:|
| 10,000 | es | filters-newest | 9.74 | 17.57 | 20.76 | 31.92 |
| 10,000 | es | geo-distance | 10.19 | 18.61 | 21.89 | 31.27 |
| 10,000 | es | text-newest | 10.27 | 18.26 | 21.45 | 31.04 |
| 10,000 | pg | filters-newest | 6.22 | 11.61 | 13.75 | 18.50 |
| 10,000 | pg | geo-distance | 9.68 | 19.12 | 22.36 | 28.95 |
| 10,000 | pg | text-newest | 7.17 | 12.80 | 14.95 | 20.22 |
| 10,000 | pg-serial | filters-newest | 5.40 | 9.25 | 11.00 | 15.20 |
| 10,000 | pg-serial | geo-distance | 7.24 | 13.08 | 15.47 | 21.43 |
| 10,000 | pg-serial | text-newest | 6.41 | 10.78 | 12.75 | 17.92 |
| 100,000 | es | filters-newest | 6.52 | 10.21 | 11.69 | 15.03 |
| 100,000 | es | geo-distance | 7.50 | 11.51 | 13.11 | 16.98 |
| 100,000 | es | text-newest | 6.51 | 10.16 | 11.69 | 15.38 |
| 100,000 | pg | filters-newest | 23.99 | 38.17 | 41.94 | 55.96 |
| 100,000 | pg | geo-distance | 85.33 | 119.83 | 127.56 | 158.60 |
| 100,000 | pg | text-newest | 10.44 | 18.06 | 20.98 | 26.48 |
| 100,000 | pg-serial | filters-newest | 22.92 | 34.06 | 37.44 | 43.70 |
| 100,000 | pg-serial | geo-distance | 84.04 | 113.19 | 123.93 | 145.46 |
| 100,000 | pg-serial | text-newest | 9.94 | 15.59 | 17.93 | 22.05 |
| 1,000,000 | es | filters-newest | 11.14 | 18.49 | 21.08 | 26.00 |
| 1,000,000 | es | geo-distance | 25.45 | 35.73 | 39.28 | 48.87 |
| 1,000,000 | es | text-newest | 10.87 | 17.98 | 20.67 | 25.58 |
| 1,000,000 | pg | filters-newest | 209.69 | 1542.50 | 1690.28 | 1860.03 |
| 1,000,000 | pg | geo-distance | 1437.83 | 1755.51 | 1866.05 | 3123.19 |
| 1,000,000 | pg | text-newest | 46.21 | 55.90 | 59.63 | 76.99 |
| 1,000,000 | pg-serial | filters-newest | 61.45 | 202.62 | 257.06 | 262.24 |
| 1,000,000 | pg-serial | geo-distance | 5346.32 | 5598.19 | 5672.27 | 5674.04 |
| 1,000,000 | pg-serial | text-newest | 24.30 | 36.37 | 49.78 | 54.07 |

| Rows | Run | Container | Integrated CPU % (one core=100%) | Throttled periods | Throttled ms |
|---:|---|---|---:|---:|---:|
| 10,000 | es | es | 192.6 | 0 | 0.0 |
| 10,000 | es | pg | 0.6 | 0 | 0.0 |
| 10,000 | pg | es | 1.1 | 0 | 0.0 |
| 10,000 | pg | pg | 189.6 | 0 | 0.0 |
| 10,000 | pg-serial | es | 1.6 | 0 | 0.0 |
| 10,000 | pg-serial | pg | 191.6 | 0 | 0.0 |
| 100,000 | es | es | 173.5 | 0 | 0.0 |
| 100,000 | es | pg | 0.7 | 0 | 0.0 |
| 100,000 | pg | es | 0.9 | 0 | 0.0 |
| 100,000 | pg | pg | 198.5 | 0 | 0.0 |
| 100,000 | pg-serial | es | 0.8 | 0 | 0.0 |
| 100,000 | pg-serial | pg | 198.9 | 0 | 0.0 |
| 1,000,000 | es | es | 195.1 | 0 | 0.0 |
| 1,000,000 | es | pg | 0.9 | 0 | 0.0 |
| 1,000,000 | pg | es | 0.9 | 0 | 0.0 |
| 1,000,000 | pg | pg | 187.4 | 0 | 0.0 |
| 1,000,000 | pg-serial | es | 0.8 | 0 | 0.0 |
| 1,000,000 | pg-serial | pg | 123.5 | 0 | 0.0 |

| Rows | Run | Query | Custom plans | Generic plans | max_parallel_workers_per_gather |
|---:|---|---|---:|---:|---|
| 10,000 | pg | filters-newest | 40 | 6704 | 2 |
| 10,000 | pg | geo-distance | 40 | 6704 | 2 |
| 10,000 | pg | text-newest | 6746 | 0 | 2 |
| 10,000 | pg-serial | filters-newest | 40 | 8245 | 0 |
| 10,000 | pg-serial | geo-distance | 40 | 8244 | 0 |
| 10,000 | pg-serial | text-newest | 8285 | 0 | 0 |
| 100,000 | pg | filters-newest | 40 | 1363 | 2 |
| 100,000 | pg | geo-distance | 40 | 1361 | 2 |
| 100,000 | pg | text-newest | 1403 | 0 | 2 |
| 100,000 | pg-serial | filters-newest | 40 | 1420 | 0 |
| 100,000 | pg-serial | geo-distance | 40 | 1419 | 0 |
| 100,000 | pg-serial | text-newest | 1460 | 0 | 0 |
| 1,000,000 | pg | filters-newest | 32 | 25 | 2 |
| 1,000,000 | pg | geo-distance | 40 | 17 | 2 |
| 1,000,000 | pg | text-newest | 58 | 0 | 2 |
| 1,000,000 | pg-serial | filters-newest | 9 | 0 | 0 |
| 1,000,000 | pg-serial | geo-distance | 2 | 0 | 0 |
| 1,000,000 | pg-serial | text-newest | 5 | 0 | 0 |

| Rows | Backend | Query (single client) | Samples | P50 ms | P95 ms | Max ms |
|---:|---|---|---:|---:|---:|---:|
| 10,000 | pg | text-newest | 60 | 1.93 | 2.43 | 2.66 |
| 10,000 | pg | filters-newest | 60 | 1.15 | 1.78 | 4.08 |
| 10,000 | pg | geo-distance | 60 | 2.99 | 3.53 | 3.96 |
| 10,000 | es | text-newest | 60 | 2.96 | 4.26 | 4.74 |
| 10,000 | es | filters-newest | 60 | 1.91 | 2.71 | 3.09 |
| 10,000 | es | geo-distance | 60 | 2.32 | 3.26 | 3.55 |
| 100,000 | pg | text-newest | 60 | 2.38 | 3.15 | 4.38 |
| 100,000 | pg | filters-newest | 60 | 6.28 | 8.73 | 10.05 |
| 100,000 | pg | geo-distance | 60 | 18.05 | 24.74 | 35.71 |
| 100,000 | es | text-newest | 60 | 1.17 | 1.54 | 1.90 |
| 100,000 | es | filters-newest | 60 | 1.23 | 2.13 | 3.05 |
| 100,000 | es | geo-distance | 60 | 2.09 | 4.49 | 6.83 |
| 1,000,000 | pg | text-newest | 60 | 7.90 | 9.32 | 13.01 |
| 1,000,000 | pg | filters-newest | 60 | 102.57 | 126.00 | 138.66 |
| 1,000,000 | pg | geo-distance | 60 | 315.43 | 349.49 | 359.25 |
| 1,000,000 | es | text-newest | 60 | 3.18 | 4.09 | 4.33 |
| 1,000,000 | es | filters-newest | 60 | 3.45 | 4.78 | 5.55 |
| 1,000,000 | es | geo-distance | 60 | 10.19 | 11.42 | 13.35 |

| Rows | Query | Plan | Execution ms | Planning ms | Workers launched | Scan nodes |
|---:|---|---|---:|---:|---:|---|
| 10,000 | text-newest | custom | 1.46 | 0.19 | 0 | Index Scan listings_public_newest; Seq Scan |
| 10,000 | text-newest | generic | 3.47 | 0.02 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 10,000 | text-newest | customSerial | 1.16 | 0.11 | 0 | Index Scan listings_public_newest; Seq Scan |
| 10,000 | filters-newest | custom | 2.17 | 0.14 | 0 | Index Scan listings_public_newest; Seq Scan |
| 10,000 | filters-newest | generic | 0.54 | 0.01 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 10,000 | filters-newest | customSerial | 2.92 | 0.30 | 0 | Index Scan listings_public_newest; Seq Scan |
| 10,000 | geo-distance | custom | 2.35 | 0.18 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 10,000 | geo-distance | generic | 2.86 | 0.02 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 10,000 | geo-distance | customSerial | 2.29 | 0.16 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 100,000 | text-newest | custom | 1.81 | 0.16 | 0 | Index Scan listings_public_newest; Seq Scan |
| 100,000 | text-newest | generic | 21.65 | 0.01 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 100,000 | text-newest | customSerial | 1.96 | 0.12 | 0 | Index Scan listings_public_newest; Seq Scan |
| 100,000 | filters-newest | custom | 3.36 | 0.17 | 0 | Index Scan listings_public_newest; Seq Scan |
| 100,000 | filters-newest | generic | 7.10 | 0.01 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 100,000 | filters-newest | customSerial | 3.52 | 0.16 | 0 | Index Scan listings_public_newest; Seq Scan |
| 100,000 | geo-distance | custom | 20.96 | 0.22 | 2 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 100,000 | geo-distance | generic | 23.02 | 0.02 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 100,000 | geo-distance | customSerial | 30.43 | 0.23 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 1,000,000 | text-newest | custom | 7.17 | 0.11 | 0 | Index Scan listings_public_newest; Seq Scan |
| 1,000,000 | text-newest | generic | 456.84 | 0.01 | 2 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 1,000,000 | text-newest | customSerial | 7.84 | 0.17 | 0 | Index Scan listings_public_newest; Seq Scan |
| 1,000,000 | filters-newest | custom | 11.68 | 0.28 | 0 | Index Scan listings_public_newest; Seq Scan |
| 1,000,000 | filters-newest | generic | 118.51 | 0.01 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 1,000,000 | filters-newest | customSerial | 12.25 | 0.14 | 0 | Index Scan listings_public_newest; Seq Scan |
| 1,000,000 | geo-distance | custom | 550.67 | 0.32 | 2 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |
| 1,000,000 | geo-distance | generic | 2775.93 | 0.06 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_public_price; Bitmap Index Scan listings_search_english; Seq Scan |
| 1,000,000 | geo-distance | customSerial | 421.74 | 0.26 | 0 | Bitmap Heap Scan; Bitmap Index Scan listings_search_english; Seq Scan |

| Rows | Run | RSS sum peak MiB | PSS peak MiB | Samples |
|---:|---|---:|---:|---:|
| 10,000 | es | 1015.4 | 993.4 | 3 |
| 10,000 | pg | 433.0 | 74.2 | 4 |
| 10,000 | pg-serial | 433.2 | 73.0 | 3 |
| 100,000 | es | 1061.3 | 1038.4 | 4 |
| 100,000 | pg | 1015.2 | 160.7 | 4 |
| 100,000 | pg-serial | 1021.3 | 150.5 | 4 |
| 1,000,000 | es | 1180.1 | 1157.3 | 4 |
| 1,000,000 | pg | 2777.9 | 301.7 | 3 |
| 1,000,000 | pg-serial | 2165.4 | 398.6 | 4 |

| Rows | PG total MiB | PG indexes MiB | PG GIN MiB | ES store MiB |
|---:|---:|---:|---:|---:|
| 10,000 | 12.56 | 7.11 | 4.20 | 1.99 |
| 100,000 | 87.14 | 37.86 | 13.91 | 18.43 |
| 1,000,000 | 828.34 | 340.80 | 102.59 | 175.28 |

| Rows | Visibility samples | P50 ms | P95 ms | P99 ms | Max ms |
|---:|---:|---:|---:|---:|---:|
| 10,000 | 60 | 666.65 | 1080.12 | 1130.02 | 1130.02 |
| 100,000 | 60 | 691.82 | 1056.29 | 1082.87 | 1082.87 |
| 1,000,000 | 60 | 586.59 | 1087.35 | 1146.05 | 1146.05 |

| Fault | Recovery/check window ms | Missing | Extra | Changed |
|---|---:|---:|---:|---:|
| archive | 19957.4 | 0 | 0 | 0 |
| duplicate-out-of-order | 9837.3 | 0 | 0 | 0 |
| kill-backlog | 10802.2 | 0 | 0 | 0 |
| partial-429 | 8598.9 | 0 | 0 | 0 |
| partial-503 | 8904.7 | 0 | 0 | 0 |
| rebuild | 10145.0 | 0 | 0 | 0 |

| Rebuild committed writes | After snapshot LSN | Writer s | Writes/s | SHARE lock ms |
|---:|---:|---:|---:|---:|
| 44 | 40 | 3.1 | 14.4 | 662 |
