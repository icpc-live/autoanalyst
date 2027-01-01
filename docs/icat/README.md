# iCAT before and after the v3 rewrite

Both versions replayed the [same contest](../../tests/e2e/contest.ndjson) in Chromium. South edited `A.cpp` at minute five, solved Bridges at minute seven and finished ahead of North. Ada posted `Watch #t2 on #pA` in both versions.

Select a screenshot to open it at full size.

## Follow commentary

Legacy shows four fixed feeds with pause and sort controls. In v3, Ada filters just **Human commentary** to `Watch`. The other three panels keep their own filters. Analysts can rearrange the panels and save the layout.

| Legacy | v3 |
| --- | --- |
| [![Legacy overview with four fixed feeds and Ada’s highlighted note](legacy-workspace.png)](legacy-workspace.png) | [![v3 workspace with Watch applied to Human commentary only](v3-workspace.png)](v3-workspace.png) |

## Read the standings

North solved A on its second attempt. Legacy shows `2 (32)`. V3 shows the solve at `00:12:00` and lists the penalty of **32** separately. The extra 20 minutes came from the wrong answer. South’s seven-minute solve carries the **First** badge.

| Legacy | v3 |
| --- | --- |
| [![Legacy scoreboard showing South at 1 (7) and North at 2 (32)](legacy-scoreboard.png)](legacy-scoreboard.png) | [![v3 scoreboard separating attempts, solve times and penalties](v3-scoreboard.png)](v3-scoreboard.png) |

## Investigate problem A

Legacy puts statistics and charts above three feeds. V3 puts the three submissions first. Open `#101` to inspect North’s wrong answer, `#102` for South’s first solve or `#103` for North’s successful retry.

| Legacy | v3 |
| --- | --- |
| [![Legacy Bridges statistics, charts and three feeds](legacy-problem.png)](legacy-problem.png) | [![v3 Bridges with three linked submissions, verdicts and editing activity](v3-problem.png)](v3-problem.png) |

## Trace South’s first solve

Legacy puts the `A.cpp` edit and the accepted run in separate feeds below the chart. In v3, **Zoom in** shows the first quarter of the contest. The blue bar marks the edit at minute five. The green dot marks submission `#102` at minute seven.

| Legacy | v3 |
| --- | --- |
| [![Legacy South University page with an edit feed and a submissions feed](legacy-team.png)](legacy-team.png) | [![v3 South University page with the chart zoomed to the edit and accepted run](v3-team.png)](v3-team.png) |

## Capture details

The legacy PHP pages came from `7753fa6` and used a locally built Katalyzer distribution with disposable MySQL. The v3 pages came from `c1265bf` and used disposable PostgreSQL. Both runs used the [same example edit](../../api/src/test/resources/contracts/v1/edit-batch.json) and a 1420 × 860 viewport. The scoreboard images show the top 410 pixels.

The two versions assign different contest times to the note posted after the replay. Legacy displays minute zero and v3 displays the contest finish at five hours.
