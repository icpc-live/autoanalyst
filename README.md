# AutoAnalyst v3

AutoAnalyst helps programming contest analysts follow submissions, standings and team activity, write commentary and share updates with a broadcast.

**The rewrite is underway on `autoanalyst-v3`.** This branch has no runnable application yet. For the existing application, see [master](https://github.com/icpc-live/autoanalyst/tree/master).

## How the components fit together

The AutoAnalyst API ingests a contest through live-v3, stores its history in PostgreSQL and provides replayable feeds. Katalyzer computes standings and automatic commentary. Code Analyzer tracks edits from team backups. Analysts use iCAT to explore the contest and contribute notes. Broadcast clients receive commentary through the existing CLICS interface.

- [Design](docs/autoanalyst-api-design.md) covers the component contracts, replay and recovery guarantees.
- [Implementation plan](docs/implementation-plan.md) tracks milestones, verification steps and planned build commands.
- [Repository guide](AGENTS.md) describes the development workflow.
- [Recovery runbook](docs/generation-recovery.md) covers a runaway rule or oversized generation.

## Reference contest

The [local replay fixture](tests/e2e/contest.ndjson) contains 17 CLICS events from the [legacy end-to-end test](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/tests/e2e/test_contest.py). Both teams attempt Bridges, whose ID is `bridges` and label is A.

| Contest minute | Team | Submission | Result |
|---|---|---|---|
| 3 | North (Owls) | 101 | Wrong answer |
| 7 | South (Foxes) | 102 | Accepted, first solve |
| 12 | North (Owls) | 103 | Accepted |

South finishes first with 7 penalty minutes. North finishes second with 32, including 20 minutes for the wrong answer. The fixture contains only contest events. The browser scenario adds edit activity and an analyst note separately.

## License

[MIT](LICENSE.md)
