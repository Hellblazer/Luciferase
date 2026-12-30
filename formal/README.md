# TLA+ models

**Last Updated**: 2026-12-29

Small models of rules in this repository, checked with TLC. A model that passes shows that the rules hold within its
bounds. It does not show that the Java does the same.

| Directory | What it models |
| --- | --- |
| [ownership](ownership/README.md) | RDR-025: how regions change hands, and the takeover of a dead node's entities |

## Check them

```bash
java formal/CheckModels.java
```

It needs a JDK 25 and nothing else. The first run gets the TLA+ tools 1.7.4 from their GitHub release into
`~/.cache/delos/tla` and verifies the checksum. The output of each run is in `formal/target/tla`. The workflow
`formal.yml` does the same for a pull request that changes `formal`.

Each configuration is listed in [models.txt](models.txt) with the result expected: `holds`, or the invariant that it
violates. One that is not listed fails the check. A rule under test has at least one control, the same model without
that rule, which has to fail. The script and this way of working come from the Delos repository.
