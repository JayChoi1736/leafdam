# 에이전트 작업 규칙

- 기능·문서·테스트 PR의 기준 브랜치는 `dev`다. `main`으로 PR을 보내지 않는다.
- `main`은 `sign-off/vX.Y.Z-rc.N` PR로만 바뀐다. `sign-off/*` 브랜치, 출시 PR, 백머지 PR, 태그, `scripts/release_*.sh`, `release-*.yml` 실행은 사람이 하는 출시 절차이므로 건드리지 않는다.
- `dev`와 `main`은 ruleset으로 보호된다. 직접 push, 강제 push, 삭제는 안 되고 PR의 Android CI 세 job이 통과해야 머지된다. 자세한 내용은 [docs/ci.md](docs/ci.md), [docs/release.md](docs/release.md)를 따른다.
- CI job 이름을 바꾸면 ruleset도 함께 바꿔야 하므로 사용자에게 알린다.
