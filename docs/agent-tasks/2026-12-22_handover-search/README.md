# Case handover candidate search · #1993 · v2.0.22

A counsellor who covers one small department can wait for the service to
load thousands of unrelated cases before seeing 15 results. The scan now
discards centres without topics and cases with no matching main or additional
topic before materializing the list. A blank search omits both person joins.
Text search stops at the first visible match to avoid unnecessary decoding.

## Results on the PR base

On dev `7c260a792`, a reader eligible for 100 out of 10,000 candidates
saw **16.45× and 10.70× faster warm p95** for a blank first page. The
ordinary reader, eligible for 7,000 cases, saw **3.99× and 1.07×**.
Broad text searches and queries matching only restricted rooms can be
slower. The 10× gain depends on how many cases can be discarded early.

[Method and commands](method.md) · [PR base measurements](confirmation.csv) ·
[Initial measurements](results.csv) · [Larger buffer pool](control.csv).
Each file covers all three sizes and nine scenarios. It separates endpoint,
selection and projection timings, row and call counts, and failures. The
tests call the controller method using real JPA on local MariaDB with
synthetic data. Matrix and Agency are counted doubles.

The PR base series used a 16 MiB buffer pool and four clean container runs.
There were no unexpected failures in 6,588 observations. Each cell below
shows endpoint p50 / p95 in milliseconds from 40 warm calls. A is dev and
B includes the change. Ratios divide the original p95 by the changed p95
before rounding. A value below 1 means a slowdown.

| Candidates | Case | A1 | B1 | A/B p95 | B2 | A2 | A/B p95 |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 100 | first | 22.4 / 41.8 | 22.7 / 41.2 | 1.02× | 24.4 / 43.5 | 25.7 / 34.6 | 0.80× |
| 100 | narrow | 13.0 / 16.4 | 7.0 / 11.1 | 1.48× | 7.5 / 14.9 | 12.0 / 15.3 | 1.03× |
| 1,000 | first | 27.7 / 41.7 | 19.7 / 27.9 | 1.49× | 19.9 / 53.8 | 29.4 / 41.2 | 0.77× |
| 1,000 | narrow | 27.0 / 35.8 | 7.7 / 9.0 | 3.99× | 13.6 / 19.5 | 24.4 / 31.0 | 1.59× |
| 10,000 | first | 274.9 / 413.0 | 88.2 / 103.4 | 3.99× | 188.0 / 309.3 | 250.4 / 331.9 | 1.07× |
| 10,000 | deep | 266.3 / 358.8 | 86.0 / 133.5 | 2.69× | 190.3 / 229.7 | 262.0 / 354.5 | 1.54× |
| 10,000 | empty | 321.5 / 530.2 | 79.5 / 91.3 | 5.80× | 190.2 / 218.5 | 230.4 / 297.2 | 1.36× |
| 10,000 | archive | 260.4 / 333.2 | 88.9 / 136.0 | 2.45× | 178.0 / 237.2 | 262.2 / 347.1 | 1.46× |
| 10,000 | text | 253.5 / 338.0 | 250.9 / 338.6 | 1.00× | 316.8 / 443.7 | 277.1 / 357.1 | 0.80× |
| 10,000 | restricted | 288.1 / 378.0 | 267.5 / 389.7 | 0.97× | 301.5 / 363.3 | 242.2 / 314.9 | 0.87× |
| 10,000 | none | 228.2 / 294.3 | 2.5 / 3.5 | 84.91× | 1.8 / 3.4 | 219.4 / 281.3 | 81.62× |
| 10,000 | narrowText | 291.4 / 338.5 | 88.7 / 132.0 | 2.57× | 114.0 / 168.1 | 304.0 / 413.2 | 2.46× |
| 10,000 | narrow | 321.8 / 446.9 | 19.9 / 27.2 | 16.45× | 27.1 / 35.9 | 307.0 / 384.6 | 10.70× |

At 10,000 candidates, the narrow reader's projection shrank from 10,000
rows to 100. Projection p95 fell from 241.2 to 20.7 ms and from 207.0 to
24.6 ms. Selection p95 fell from 444.0 to 25.3 ms and from 379.8 to 31.6 ms.
Both orders went from 38 to 7 SELECTs and 49,935 to 12,135 rows read,
with zero Matrix calls and one Agency call. Connection-cold endpoint p95
improved by 13.99× and 13.54×.

The ordinary first page used 26 SELECTs before and 24 after, with one call
to each dependency. A1 and A2 read 44,040 rows. B1 read 24,040 and B2 read
59,040 despite both projecting 9,000 rows. From B1 to B2, median projection
time rose from 40.9 to 77.0 ms. Median selection time outside the projection
rose from 43.3 to 109.3 ms, computed by subtracting the nested durations
within each request before taking the median. These request-level counters
cannot identify the plan for each individual statement.

Broad name search p95 rose by 0.6 ms and 86.6 ms. Restricted-room p95
also rose in both orders. At 100 and 1,000 candidates even the ordinary
first page was slower in the reverse order. These data do not establish
a consistent gain for those workloads.

## Initial comparison on dev `12c87855a`

With 10,000 candidates and 100 eligible cases, warm p95 for a blank first
page **improved by 16.2× and 15.3×** in the two run orders on the default
MariaDB container. The projection shrank from 10,000 rows to 100. Selection
p95, including exact access checks, fell from 403.8 to 21.7 ms and from
376.1 to 22.1 ms. Projection p95 fell from 221.5 to 15.5 ms and from
240.6 to 18.3 ms. Connection-cold endpoint p95 improved by 8.3× and
11.3×. A reader without any assigned topics skips the scan entirely.

The ordinary reader qualifies for 7,000 cases. Here the first page improved
by **2.0× and 3.6×** at warm p95. The broad name search still loads names
for 9,000 candidates and had mixed results. Its warm p95 fell by 32 ms in
one order and rose by 23 ms in the other. The restricted-room query also
had mixed results. Neither supports a general 10× claim. For small datasets
the fixed costs and run-to-run variation can dominate. For example, at 100
candidates the narrow reader's p95 rose from 18.2 to 26.6 ms in reverse order.

### Default container, 16 MiB InnoDB buffer pool

Ordinary first page. Times are endpoint p50 / p95 in milliseconds, 40 warm
requests per cell. A is dev and B is the change. The two pairs run in opposite
orders. The counters are per request and agreed in both orders.

| Candidates | A1 | B1 | B2 | A2 | SELECTs A → B | Rows read A → B | Matrix / Agency |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 100 | 24.0 / 63.1 | 17.6 / 23.0 | 19.0 / 23.7 | 22.2 / 29.2 | 10 → 10 | 601 → 411 | 1 / 1 |
| 1,000 | 24.6 / 32.9 | 21.0 / 28.0 | 19.1 / 26.3 | 24.1 / 32.1 | 10 → 10 | 5,641 → 3,741 | 1 / 1 |
| 10,000 | 244.2 / 314.4 | 98.3 / 157.2 | 74.6 / 105.2 | 258.8 / 378.4 | 26 → 24 | 44,040 → 24,040 | 1 / 1 |

All scenarios at 10,000 candidates, same units. A/B divides the original
p95 by the changed p95. A ratio below 1 means a slowdown.

| Case | A first | B second | A/B p95 | B first | A second | A/B p95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| first | 244.2 / 314.4 | 98.3 / 157.2 | 2.00× | 74.6 / 105.2 | 258.8 / 378.4 | 3.60× |
| deep | 235.3 / 274.8 | 104.0 / 162.2 | 1.69× | 83.1 / 127.1 | 266.1 / 376.5 | 2.96× |
| empty | 232.7 / 298.8 | 96.3 / 132.1 | 2.26× | 77.6 / 95.6 | 277.0 / 460.9 | 4.82× |
| archive | 225.1 / 262.4 | 82.7 / 111.8 | 2.35× | 85.9 / 142.4 | 264.1 / 322.6 | 2.27× |
| text | 260.6 / 355.9 | 252.5 / 324.0 | 1.10× | 252.2 / 373.4 | 268.2 / 350.3 | 0.94× |
| restricted | 246.4 / 362.7 | 265.0 / 315.4 | 1.15× | 260.8 / 327.1 | 258.3 / 322.7 | 0.99× |
| none | 204.1 / 232.1 | 1.9 / 3.5 | 66.40× | 1.8 / 3.5 | 199.4 / 250.0 | 70.88× |
| narrowText | 279.1 / 410.1 | 88.0 / 107.0 | 3.83× | 90.5 / 111.9 | 283.7 / 362.5 | 3.24× |
| narrow | 302.8 / 408.1 | 20.8 / 25.2 | 16.21× | 20.7 / 25.1 | 307.3 / 383.4 | 15.28× |

For the narrow reader, SELECTs fell from 38 to 7, rows read from 49,935
to 12,135. This page used one Agency call and no Matrix call. Empty pages
used neither. The broker and mail system are outside this search.

A separate MariaDB `ANALYZE` on the synthetic 10,000-case data showed
why a false join condition was insufficient. MariaDB still looked up user
and consultant rows by primary key, then discarded them. Removing those
joins leaves only session and topic reads in the blank projection. For
text queries the joins remain. `ANALYZE FORMAT=JSON` showed physical page
reads even on repeated runs. Database buffer pressure is a possible source
of variation. These diagnostics do not establish the cause of each slow
sample.

### Larger pool control, 256 MiB

Same dataset, 120 warm calls per cell. First-page p95 improved by 2.39×
and 1.75×. The broad name query improved in both orders here. The narrow
blank search improved by 6.95× and 12.09×. A tenfold speedup therefore
depends on the data and the run. There were no unexpected failures in the
19,656 first, connection-cold and warm observations across both series.

| Case | A first | B second | A/B p95 | B first | A second | A/B p95 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| first | 162.6 / 267.1 | 79.0 / 111.9 | 2.39× | 82.3 / 135.3 | 141.7 / 236.2 | 1.75× |
| deep | 165.3 / 239.8 | 82.3 / 128.9 | 1.86× | 79.8 / 135.3 | 138.5 / 261.9 | 1.94× |
| empty | 143.1 / 186.7 | 85.1 / 137.6 | 1.36× | 73.6 / 121.1 | 165.7 / 308.8 | 2.55× |
| archive | 150.0 / 208.9 | 87.5 / 113.3 | 1.84× | 79.3 / 109.2 | 136.0 / 165.7 | 1.52× |
| text | 159.7 / 236.1 | 114.8 / 159.0 | 1.48× | 123.9 / 166.4 | 138.8 / 199.3 | 1.20× |
| restricted | 156.3 / 222.6 | 127.2 / 176.6 | 1.26× | 116.3 / 152.5 | 131.1 / 181.4 | 1.19× |
| none | 133.9 / 193.5 | 2.4 / 4.2 | 46.39× | 1.6 / 2.4 | 108.4 / 165.6 | 69.92× |
| narrowText | 168.6 / 225.4 | 31.0 / 47.5 | 4.74× | 28.4 / 36.7 | 167.6 / 236.7 | 6.44× |
| narrow | 175.4 / 229.9 | 22.8 / 33.1 | 6.95× | 19.3 / 23.5 | 196.0 / 283.6 | 12.09× |

Identical fixtures did not guarantee identical physical plans. For example,
the original first page read 86,040 rows in A3 and 44,040 in A4 for the
same 26 SELECTs and 10,000 projections. B3 and B4 both read 24,040 rows.
The counts are measurements per run. They are unsuitable as absolute
production limits. See the CSVs for all counter ranges.

The comparison pins both sides to dev `12c87855a`. The branch was rebased
after the runs. In particular #1997 added an unrelated retention query to
`SessionRepository`. Applying the source diff at `79697c2b7` to the measured
dev reproduced the exact source tree of B. The delivery checks below use
the newer base `7c260a792`.

## Safety and verification

* Only the search, its projection and its repository query changed in production.
  The caller's existing department function supplies both the coarse topic union
  and the per-centre exact check. The SQL predicate is necessary but insufficient
  for access. For example, a topic held only at centre A never suffices for a
  case at centre B. The additional-topic check still uses the case's centre.
  The same members-only and orphan rule, tenant filter, query visibility and DTO
  mapping run before the same handover status enrichment. There is no paging
  in SQL and no eligibility cache across requests.
* #1975 remains the privacy baseline. Searching for an out-of-scope first name,
  surname or username finds nothing. The real-name fallback for internal names
  stays hidden too. The Matrix and Agency lookups still occur outside the read
  transaction. An unavailable membership grants no team read. A directory
  failure retains only the agency ID. The service tests also cover an exception
  from Matrix, access expiry during enrichment and rejected callers.
* #1459 supplied the existing projection and snapshot boundary. No recovery,
  roster, policy, transition, schema or shared CI changes. The remaining work
  in #1454 is outside this search. #1998 for #1959 changes other files.
* Local only. The parent workspace instructions and shared harness were absent.
  Repository instructions, platform standards, source and fixtures were read
  directly. The graph predates this revision. No approved test credentials
  were configured. The documented SigNoz UI was blocked by the proxy (403).
  Local Mailpit HTTP and SMTP and RabbitMQ ports were closed. Live trace,
  mailbox and broker checks remain unverified. No messages were sent or
  consumed. No deployment or shared environment changes.

### Regression tests

The initial characterization ran against dev before production changes.
The three scope tests failed there. With no topics the scan still ran, an
unassigned centre reached the query, and the repository returned three rows
when only two could match. After the topic prefilter all three passed.
A separate regression assertion then failed because blank HQL still selected
usernames. It passed after removing both person joins for blank queries.
The 38 focused search and projection cases passed after both fixes.
A fifth test caught an unnecessary username read on an already matching
case. All 36 candidate service cases passed after short-circuiting.

```bash
./mvnw -B -ntp clean test
./mvnw -B -ntp package -Dskip.unit-tests=true -Dskip.integration-tests=true
./mvnw -B -ntp surefire:test \
  -Dtest=CaseHandoverServiceTest,CaseHandoverControllerTest,SessionRepositoryIT,ConsultantListOwnerNameTenantParityIT,ConsultantListOwnerNameQueryBudgetIT
```

All 12,203 unit tests passed. Packaging and the bound Spotless check passed.
All 510 tests in the focused run passed, including 33 repository and tenant
integration tests on H2. The focused run overlaps the unit suite.

Two standalone checks of the optimized version on `7c260a792` passed, one
before and one after adding SQL and logical read limits to the benchmark.
At 10,000 candidates the first page measured 91.2 / 146.1 and 91.1 / 127.0 ms
warm p50 / p95, 24 SELECTs and 24,040 rows read. The narrow reader measured
22.2 / 28.3 and 24.9 / 64.3 ms with identical counters, 7 SELECTs and 12,135
rows read. These checks illustrate tail variation and are excluded from
the paired comparisons.

The original counter assertions accepted simulated per-case SELECTs and
excessive reads. The new limits rejected both and accepted all 21,420
recorded requests replayed from the first eight runs and the first standalone
check, including the correctness checks. A local discovery test reproduced
one skipped test in the mandatory H2 suite. Renaming the optional
benchmark to `CandidateSearchMariaDbBenchmark` kept it out of that suite
without changing CI. See the [explicit command](method.md#local-environment-and-commands).
