# branchproof

**Finds branches that merge cleanly but break together.** For Java and Spring.

[한국어](README.ko.md)

Ten coding agents, ten branches, all green. Git merges every one of them. Then `main` does not compile, or it compiles and Spring dies on startup. Branchproof tells you before you merge which branches conflict, in what order to land the others, and what to fix.

```
$ branchproof 'agent/*'

NO CONFLICT FOUND, merge in this order
  1. agent/docs
  2. agent/invoices  (UNDECIDED, only partly checked)
  ...
HELD agent/toss-pay  (with agent/subscriptions)
  [boot] SubscriptionService injects one PayGateway, but 2 beans match
```

## If you have a merge queue

- A merge queue builds and tests pull requests in the order they are queued. Keep it: it runs your tests, branchproof does not.
- Branchproof looks earlier, at all open branches at once, and names the two that clash, the line and the reason.
- Without a queue it finds the clashes that no single pull request's CI can see.

## Try it

Needs a JDK 17+ and git 2.38+. There are no other dependencies.

```
./build.sh
./demo.sh                                  # nine branches, git merges all of them
./branchproof -C demo-shop --html report.html
```

## Use it

```
branchproof                        # every unmerged local branch
branchproof 'agent/*' --base main  # some branches
branchproof 'origin/*'           # remote branches; also what a fresh clone checks by default
branchproof --worktrees            # live worktrees, uncommitted work included
branchproof --prompts fixes/       # one fix instruction per held branch, for a coding agent
branchproof --json -               # for scripts; exit code is 1 when anything is held
```

Pull requests from forks can be fetched as branches first:

```
git fetch origin pull/12/head:pr-12 pull/15/head:pr-15
branchproof pr-12 pr-15
```

Branchproof works without your libraries, but sees more with them:

```
mvn dependency:build-classpath -Dmdep.outputFile=cp.txt
branchproof --classpath @cp.txt
```

It never writes to your repository. Virtual merges live in a temporary object store.

## Flyway check for pull requests

Two pull requests both add a `V7__` migration. Both are green, git merges both, and then Flyway refuses to start. This GitHub Action fails the newer one before that happens and tells it the next free number.

```yaml
# .github/workflows/flyway.yml
name: Flyway versions
on:
  pull_request:
  workflow_dispatch:
permissions:
  contents: read
  pull-requests: read
jobs:
  flyway:
    runs-on: ubuntu-latest
    steps:
      - uses: jeongilpum0327-eng/branchproof@v0.3.1
```

Start it by hand from the Actions tab to list every clash that is open right now. It reads file names, and Flyway settings when they matter, through the GitHub API: no checkout, no build, no comments, no write access. Set `mode: warn` under `with:` to report without failing.

The older pull request keeps its number and only gets a warning, so that not both have to change. A check does not run again by itself when another pull request changes; push or re-run it.

It also looks at the order, because a database that has run V10 refuses a V9 that arrives later:

- V10 is already on the base branch and this pull request adds V9: a warning. It is no failure by default, since both may still ship in one release. Use `order: fail` to stop it, or `order: off`.
- V9 waits in another open pull request while this one adds V10: a remark in the job summary about which has to be released first.

It says nothing about order when `outOfOrder` is switched on in an application, Flyway or `*Flyway*.java` file, or when versions are dates. If `outOfOrder` is set anywhere else, use `order: off`.

## What it finds

| When it breaks | What |
|---|---|
| compile | anything `javac` rejects in the combination and in neither branch alone |
| boot | duplicate routes, component names, `@Bean` names, JPA entity names, Flyway versions; injection that became ambiguous |
| request | routes that differ only in variable names, such as `/orders/{id}` and `/orders/{orderId}` |
| merge | ordinary git conflicts |

## How it works

A combination is broken if it has an issue that none of its parts has. Branchproof merges every pair in memory, runs the real Java compiler on it and subtracts what each branch already reports alone. Missing libraries and old errors cancel out.

It compiles only files that both branches can reach, following type names through signatures. Partial builds are only a filter: before reporting a compile conflict it confirms with complete builds. It then picks the largest compatible set of branches and checks that set as a whole, which catches conflicts that need three branches.

## Measured

| Test | Result |
|---|---|
| Rename a method in one branch, copy a class in the other (commons-lang, 80 cases). Truth: a separate `javac` run | 32 of 32 broken merges found, 0 false alarms |
| 62 real merge commits from gson, commons-lang and spring-petclinic-rest | 0 false alarms; same compile verdict as a complete rebuild every time |
| Pull requests [#2094](https://github.com/conductor-oss/conductor/pull/2094) and [#2046](https://github.com/conductor-oss/conductor/pull/2046) of Conductor, December 2026 | found: both add a Flyway migration V23, and git merges them cleanly. The author of #2094 has since moved to V24; the clash is in its commit `1e85a84f2` |
| Pull requests of Spring AI and Apache Fineract, the 60 most recent open ones each, December 2026 (3,201 pairs, no classpath) | no hidden conflict; 27 ordinary git conflicts; 1 false alarm, caused by a moved file and since fixed |
| Build and start the demo shop on Spring Boot 3.5.7 in 15 combinations (`./verify-boot.sh`) | all 15 behaved as predicted: 4 broken pairs failed, 9 single branches, the base and the safe set started |
| Spring rules on the main branches of nine projects (Conductor, DataHub, DolphinScheduler, Fineract, Halo, OpenMRS, ShenYu, Spring AI, ThingsBoard; 5,131 Spring classes), December 2026 | 0 false alarms with v0.3.1. v0.3.0 had 3, and crashed on ThingsBoard |
| Unit cases (`./test.sh`) | 88 of 88, and 30 of 30 for the action |

The 80 cases use one kind of change. They are not a detection rate for all real-world conflicts, and "0 false alarms" holds for the listed tests only. Up to v0.3.0 the Spring rules raised false alarms for custom qualifier annotations, `@Fallback`, `@Bean(defaultCandidate = false)`, the `version` of a route, names in constants and routes that differ in the last slash. All are fixed and have test cases. Reproduce with `test/branchproof/Bench.java`.

## Limits

- `NO CONFLICT FOUND` means just that. It is no proof that the branches are safe. Branches marked UNDECIDED were only partly checked.
- Boot and request rules read source code, and stay quiet when it does not settle the matter, such as an unknown annotation next to an injected parameter. Flyway versions, ambiguous injection and routes that differ in variable names were confirmed on a running Spring Boot 3.5.7 application, one case each. Identical routes and duplicate component, `@Bean` and entity names have not been.
- Changes in behaviour that still compile and start are not detected. Keep your tests.
- Annotation processors do not run, so conflicts that involve generated code (Lombok, MapStruct) can be missed, such as a renamed field whose getter another branch calls. Errors of a single branch that may only come from missing libraries or generated code are listed as undecided, not called broken and not hidden.
- Folders below `db/migration` count as one Flyway history, unless they are named after databases, already share a version on the base branch, or the application configures `flyway.locations`.
- Not detected: a bean that one branch deletes and another one injects, circular dependencies between beans, Spring Data methods such as `findByName` after `name` was renamed, the same top-level key added twice to `application.yml`, and a property that one branch deletes and another one reads with `@Value`.
- Routes and names built from constants, and beans shared between modules, are not checked.
- When libraries are missing, `javac` itself can crash on a file, mostly on JDK 17 and 21. Branchproof carries on without the method bodies of that file and names it in the output.
- Kotlin is not supported.
- Branches that share no history with the base, such as `gh-pages`, are skipped and named in the output. Shallow clones need `git fetch --unshallow` first.
- Every run starts with a complete build of the base. For commons-lang on 2 cores, one branch takes about 7 s with `--no-tests`, and about 25 s with tests when JUnit is not on the classpath. On the same machine 60 branches of Spring AI (1,665 files) took 3 minutes, 60 of Fineract (5,945 files) took 7, and 14 of DataHub (6,123 files, with tests) took 6.
- Big projects need memory. DataHub ran with 2 GB; more is faster. Set it with `JAVA_TOOL_OPTIONS=-Xmx4g`.

## License

Apache License 2.0. See [LICENSE](LICENSE).
