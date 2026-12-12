## Summary

- Closes #

## Changes

- 

## Verification

- [ ] `./gradlew --no-daemon test shadowJar` passes
- [ ] `python3 -m unittest discover -s tests/hooks -v` passes
- [ ] Zero-intrusion contract preserved (target project `pom.xml`, `build.gradle*`, `go.mod` untouched; `bin/vericode mcp` stdout pure)
- [ ] `CHANGELOG.md` and `HANDOFF.md` updated
