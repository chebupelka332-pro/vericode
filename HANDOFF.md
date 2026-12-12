# HANDOFF — Vericode

**Снимок состояния:** 2026-12-12 | **Ветка:** `main` (`v0.2.0`) | **Теги:** `v0.1.0`, `v0.1.1`, `v0.1.2`, `v0.2.0` | **Активные worktrees:** нет

---

## 1. Контекст и цель проекта

**Vericode** (`https://github.com/chebupelka332-pro/vericode`, лицензия `MIT`) — локальный графово-верификационный движок и мульти-клиентный плагин для терминальных ИИ-агентов (`Claude Code`, `OpenAI Codex CLI`, `OpenCode`, `Antigravity CLI`).

Цель — максимально забрать у разработчика написание и построчное ревью бизнес-кода на **Java (17–25)** и **Go (1.20–1.26+)** без изобретения нового языка программирования и без тяжёлой облачной инфраструктуры. Человек работает с короткими `YAML`-паспортами и 2–5 спорными примерами, а агент пишет чистую бизнес-капсулу под внеполосным контролем (`AST Purity` → PBT (`jqwik` для Java / `VcCheck` + `vcForAll` для Go) → мутационный контроль (`PITest` для Java / AST-switch-мутатор `GoMutationRunner` для Go)).

### Ключевые утверждённые пользователем решения
- **Интеграция с целевым проектом (Вариант Б — Теневой раннер):** полная нулевая интрузивность — `pom.xml`, `build.gradle*`, `go.mod` и `go.work` целевых проектов не трогаются; компиляция, `Spoon`, `jqwik`, `PITest`, а для Go — встроенный `vericode-go-helper` и `go test -overlay` крутятся в изолированной папке `.vericode/cache/` движка.
- **Формат Паспорта (Вариант 2В — Двухслойный):** человекочитаемый языково-независимый `.vericode/specs/<Id>.yaml` + теневая проекция `.vericode/harnesses/<Id>Check.java` (`@ChecksRule("R1")`) для Java или `.vericode/harnesses/<Id>_check_test.go` (`//vericode:rule R1` / `vcForAll(t, "R1", ...)`) для Go, запираемые общим SHA-256 слепком во внешнем XDG Vault (`~/.local/share/vericode/vault/`).
- **Кристаллизация ТЗ (Вариант 3В):** в `v0.1`–`v0.2` — языково-независимая перекрёстная JSON-матрица двух субагентов (`vericode_diff_matrix`); расширение до двух исполняемых мини-оракулов (`3А`) со сжатием контрпримеров запланировано в пост-`v0.2.0` ветке.
- **Граф навигации (Вариант 4А):** встроенный `SQLite` (`.vericode/index.db`) + инкрементальный AST-индексатор (`Spoon` для Java, `go/ast` + `go/types` через `vericode-go-helper` для Go).
- **Порог мелких правок в `IDLE`:** параметризуемый в `.vericode/config.json` (`idleEditMaxLines`: `20` по умолчанию, `0` — жёсткий блок до Паспорта, `-1` — без лимита; `blockIdleBranching: true`).
- **Универсальность «песочных часов»:** единое ядро и мульти-CLI плагин сверху (`Claude Code`, `Codex`, `OpenCode`, `Antigravity`), сменный `LanguageDriver` SPI снизу (реализованы **Java 17–25** и **Go 1.20–1.26+**; Kotlin/TS/Rust/Python — в `v0.3+`).
- **Репозиторий:** один публичный монорепозиторий `chebupelka332-pro/vericode` с корневыми манифестами плагина и GitHub Releases; исходные исследовательские PDF и `my-view.md` оставлены локально в `.gitignore`.

---

## 2. Что уже сделано

| Компонент / артефакт | Статус | Детали |
|---|---|---|
| Концепция, дизайн-спека и план MVP | готов | `CONCEPT.md`, `docs/specs/2026-12-06-vericode-mvp-design.md`, `docs/plans/2026-12-06-vericode-mvp-plan.md` |
| `vericode-spi` (модели, YAML IO, `LanguageDriver`, `@ChecksRule`) | готов | `vericode-spi/src/main/java/io/vericode/spi/` |
| `vericode-core` (SQLite-граф, Zero-Trust Vault, MatrixDiffer, Evidence Card, `VericodeEngine`) | готов | `vericode-core/src/main/java/io/vericode/core/` |
| `vericode-driver-java` (Classpath, Spoon Indexer & Purity Guard, Shadow Compiler, Stub Gate, `jqwik`, `PITest`, `FastHostTestRunner`, `JUnit5ExampleExporter`) | готов | `vericode-driver-java/src/main/java/io/vericode/java/` |
| `vericode-driver-go` (`GoToolchainEnv`, `GoHelperLauncher`, встроенный `go-helper` на stdlib, `GoOverlayTestRunner`, `VcCheck`/`vcForAll`, `GoMutationRunner`, `GoExampleExporter`, `GoLanguageDriver`) | готов | `vericode-driver-go/src/main/java/io/vericode/go/`, `vericode-driver-go/src/main/resources/go-helper/` |
| `vericode-cli` (Stdio MCP-сервер 7 тулов, Picocli CLI, `HostSetupInstaller`, E2E-тесты `EndToEndWorkflowIT` и `GoEndToEndWorkflowIT`) | готов | `vericode-cli/src/main/java/io/vericode/cli/`, `vericode-cli/build/libs/vericode-all.jar` |
| Мульти-CLI плагин и `<10ms` хук (`Claude Code`, `Codex`, `OpenCode`, `Antigravity`) | готов | `bin/vericode`, `bin/vericode-hook`, `plugin.json`, `hooks.json`, `mcp_config.json`, `.mcp.json`, `.claude-plugin/`, `hooks/`, `index.js`, `codex/`, `skills/`, `AGENTS.md` |
| Тесты | готовы | Java + Go driver (`MultiLanguageCoreTest`, `GoHelperLauncherTest`, `GoLanguageDriverTest`) + E2E (`EndToEndWorkflowIT`, `GoEndToEndWorkflowIT`) + Python `tests/hooks/test_vericode_hook.py` |
| GitHub репозиторий, CI и релизы (`v0.2.0` синхронизация версий и `setup-go@v5`) | готов | `.github/workflows/ci.yml`, `.github/workflows/release.yml`, `CHANGELOG.md`, `.github/ISSUE_TEMPLATE/`, `.github/pull_request_template.md`, `scripts/sync-project-board.py` |
| Локальная установка в Antigravity CLI | готов | Обновлено до `v0.2.0` в `~/.gemini/config/plugins/vericode` через `./bin/vericode setup --host agy` |
| Мультирепо / `$HOME` / `SPEC_DRAFT` хотфикс (`v0.1.1`–`v0.1.2`) | готов | Исправлено после первой боевой обкатки на `/home/chebupelka/Source/shift-app` (`shift-profile/service`) |
| `v0.2.0`: языковой драйвер для **Go** (`vericode-driver-go`) | готов | Реализованы Задачи 1–5 по `docs/plans/2026-12-10-vericode-go-driver-plan.md`, версия поднята до `0.2.0` |
| `v0.2` (оракулы `3А`, `SpecGuard`, 5 ловушек Spring/Hibernate, `oasdiff`) | запланирован | Отложено на очередь после Go-драйвера (или параллельно) |
| `v0.3` (драйвер Kotlin/TypeScript, рантайм-трассы `ByteBuddy`/AOP) | запланирован | Не начато |

---

## 3. Краткое содержание ключевых артефактов

- `vericode-spi/src/main/java/io/vericode/spi/LanguageDriver.java:14-28` — 7-методный SPI-контракт языкового драйвера (`supportsWorkspace`, `discoverSourceFiles`, `indexFiles`, `validateAndCompileSpec`, `runVerification`, `runWiringCheck`).
- `vericode-spi/src/main/java/io/vericode/spi/model/ProjectState.java:13-115` — каноническая JSON-схема `.vericode/{config,state,locks}.json` (`TaskPhase`: `IDLE | SPEC_DRAFT | LOCKED_IMPL | WIRING | AWAITING_HUMAN | CERTIFIED`); `PassportYamlIO.jsonMapper()` сконфигурирован с `FAIL_ON_UNKNOWN_PROPERTIES=false`.
- `vericode-core/src/main/java/io/vericode/core/VericodeEngine.java:48-709` — главный фасад жизненного цикла. Проверяет поддержку драйвера до `initIfMissing`, обнаруживает дочерние проекты через `discoverChildWorkspaces` (BFS depth 4, cap 300, скип `$HOME`-шума), авто-роутит `slice`/`lockSpec`/`verify`/`wireCheck`/`requestUnlock`/`unlock` через `active-workspaces.json` и `discoverChildWorkspaces`, ведёт 3-попыточный circuit breaker (`LOCKED_IMPL` -> `AWAITING_HUMAN`), держит `TAMPER_CHECK` с авто-откатом из `SnapshotVault`.
- `vericode-core/src/main/java/io/vericode/core/vault/SnapshotVault.java:31-320` — XDG Vault (`VERICODE_VAULT_DIR` → `$XDG_DATA_HOME/vericode/vault` → `~/.local/share/vericode/vault`), хранит байтовые копии + SHA-256 и `<vaultBaseDir>/active-workspaces.json` (`{realWorkspacePath: phaseName}`).
- `vericode-driver-java/src/main/java/io/vericode/java/JavaLanguageDriver.java:75-92` — определяет реальный корень Java-проекта, явно отклоняет `user.home` без проектных маркеров.
- `vericode-driver-java/src/main/java/io/vericode/java/ast/SpoonPurityGuard.java:55` — проверяет `VC-PURE-01..05`, `VC-ANTI-01`, покрытие `@ChecksRule`, и тонкость адаптеров в `WIRING` (без циклов, `CC <= 4`).
- `vericode-driver-java/src/main/java/io/vericode/java/shadow/PitestMutationRunner.java` — генерирует синтетический JUnit Jupiter мост `*PitBridge` для запуска `jqwik`-свойств в PITest, ставит classpath в порядке `shadowClassesDir -> vericode-all.jar -> projectClasspath`, ограничивает `--mutableCodePaths` только `shadowClassesDir`, убивает потомков при таймауте.
- `vericode-cli/src/main/java/io/vericode/cli/mcp/McpStdioServer.java:206-214` — stdio JSON-RPC 2.0 (поддерживает и newline-JSON, и `Content-Length`), изолирует `System.out -> System.err` до старта движка, резолвит относительный `workspaceRoot` от `defaultWorkspaceRoot`.
- `bin/vericode-hook` — `<10ms` zero-dependency Python 3 перехватчик для всех 4 CLI. Определяет `.vericode/` от пути целевого файла (наследует корень в multi-module Gradle/Maven, не перехватывается сиротским `.vericode/` в umbrella/`$HOME`), автопереводит проект в `SPEC_DRAFT` при записи `.vericode/specs/<Id>.yaml`, использует `difflib` для подсчёта только новых строк в `IDLE`, читает `active-workspaces.json` в `on-stop`/`on-prompt`.
- Корневые документы и правила проекта: см. `README.md`, `AGENTS.md`, `CONTRIBUTING.md`, `skills/vericode-task/SKILL.md`, `skills/vericode-untangle/SKILL.md`.

---

## 4. Конвенции и предпочтения пользователя

- Общение с пользователем — **всегда на русском языке**.
- В коде не писать лишних комментариев (только если комментарий реально критичен или пользователь попросил явно).
- Коммиты в стиле Conventional Commits (`feat:`, `fix:`, `docs:`, `ci:`, `chore:`), без `Co-Authored-By` и подобных трейлеров.
- **Порядок ведения репозитория (с 2026-12-12, правило №5 в `AGENTS.md`):**
  - не пушить код напрямую в `main` — работать через короткоживущие ветки (`feat/*`, `fix/*`, `docs/*`, `chore/*`, `ci/*`) и Pull Requests с прохождением CI (`ci.yml`) и `Closes #<issue>` (`delete_branch_on_merge=true` включён на GitHub);
  - все фичи, баги и техдолг вести через **GitHub Issues + Milestones** (`v0.2.1`, `v0.2.x`, `v0.3.0`, `v1.0.0`) и синхронизировать карточками на доске **GitHub Project (`Vericode Roadmap`)** через `python3 scripts/sync-project-board.py`;
  - поддерживать `CHANGELOG.md` (`[Unreleased]` -> `[X.Y.Z]` при релизе).
- Исходные файлы `Автономные AI-харнесы для Java-бэкендов.pdf`, `Верифицируемый Язык Программирования для LLM.pdf`, `my-view.md` и `.obsidian/` остаются только локально (уже в `.gitignore`).
- Не коммитить `.jqwik-database` и `__pycache__/` (добавлены в `.gitignore`).
- По ходу диалога в этом репозитории **непрерывно актуализировать `HANDOFF.md`** при любых значимых изменениях состояния, решений, коммитов, релизов, граблей или планов (закреплено правилом №4 в `AGENTS.md`).

---

## 5. Окружение

- **ОС и железо:** Linux, 15 GiB RAM (доступно обычно 3–5 GiB; параллельные тяжёлые JVM-сборки легко упираются в память — сериализовать билды).
- **JDK:** системный `java` в `PATH` — OpenJDK 25.0.5, но проект собирается под **Java 21 LTS**: `/usr/lib/jvm/java-21-temurin-jdk` (`JAVA_HOME=/usr/lib/jvm/java-21-temurin-jdk`).
- **Gradle:** использовать `./gradlew` (Gradle 8.14.4). Системный `/var/lib/snapd/snap/bin/gradle` в песочнице не работает; `mvn` на машине не установлен (`which: no mvn`).
- **Python / Node / Go:** Python `3.15.2`, Node `v22.19.0`, Go `1.26.3` (`/usr/local/go/bin/go`, поддерживаются проекты Go `1.20–1.26+`).
- **GitHub CLI:** `gh 2.104.0`, авторизован под `chebupelka332-pro` (HTTPS, scopes `repo`, `workflow`, `gist`, `read:org`). Для `gh` и `git push`/`commit` нужен выход из песочницы (`BypassSandbox: true`).
- **Ограничения песочницы Antigravity:**
  - `.git/` монтируется **read-only** (`ro`) внутри песочницы — `git commit`, `wt`, `git push` нужно запускать с `BypassSandbox: true`;
  - в песочнице нет сети, поэтому для оффлайн-сборок использовался прогретый кэш `GRADLE_USER_HOME=/tmp/vericode-gradle-cache` и обёртка мьютекса `/tmp/vericode-test-lock` (оба лежат в `/tmp` и **стираются после перезагрузки ПК**).

---

## 6. Как собирать, тестировать и обновлять локальный плагин

Прогрев оффлайн-кэша Gradle после перезагрузки машины (1 раз с доступом в сеть, `BypassSandbox: true`):
```bash
env JAVA_HOME=/usr/lib/jvm/java-21-temurin-jdk GRADLE_USER_HOME=/tmp/vericode-gradle-cache ./gradlew --no-daemon testClasses shadowJar
```

Полный прогон Java-тестов + сборка fat-JAR в песочнице (оффлайн):
```bash
env JAVA_HOME=/usr/lib/jvm/java-21-temurin-jdk GRADLE_USER_HOME=/tmp/vericode-gradle-cache ./gradlew --offline --no-daemon test shadowJar
```

Прогон всех тестов хуков (Python):
```bash
python3 -m unittest discover -s tests/hooks -v
```

Обновление локально установленного плагина в Antigravity CLI (требует записи в `~/.gemini/config/plugins/vericode`, т.е. `BypassSandbox: true`):
```bash
./bin/vericode setup --host agy
```

Проверка регистрации плагина в Antigravity CLI:
```bash
agy plugin list
```

---

## 7. Грабли (что уже ломалось и как починено)

1. **Read-only `.git/` в песочнице ломает штатный `teamlead/scripts/test-lock`:** `test-lock` пытается создать `.git/teamlead/test.lock`, получает `Read-only file system`, глушит stderr и бесконечно крутится в `sleep 10`. Обход — мьютекс в `/tmp` (`/tmp/vericode-test-lock`), а `git commit`/`wt` запускать вне песочницы.
2. **Мультирепозитории и `$HOME` (`shift-app/shift-profile/service`):** ранее `VericodeEngine.slice`/`lockSpec` создавал сиротский `.vericode/` в зонтичной папке до проверки драйвера, а `bin/vericode-hook` брал `state.json` от `cwd` вместо пути целевого файла. Починено в `v0.1.1`–`v0.1.2`. Если в `/home/chebupelka/Source/shift-app/.vericode` осталась старая сиротская папка — лучше удалить её вручную (`rm -rf /home/chebupelka/Source/shift-app/.vericode`).
3. **Дедлок создания стабов до `vericode_lock_spec`:** в `IDLE` создание `.java`-стабов упиралось в `idleEditMaxLines=20`. Починено автопереходом в `SPEC_DRAFT` при записи `.vericode/specs/<Id>.yaml` (работает даже до создания `.vericode/` на диске).
4. **PITest 1.17.3 + jqwik 1.9.2 (PIT #1302):** `pitest-junit5-plugin` пропускает `@Property` движка `jqwik` (`0 tests`). Обход — синтетический JUnit Jupiter класс `*PitBridge` в `PitestMutationRunner`.
5. **Gradle 8.14 + Shadow 8.3.5 `DuplicatesStrategy.EXCLUDE`:** без явного `duplicatesStrategy = DuplicatesStrategy.INCLUDE` перед `mergeServiceFiles()` (и без отказа от `minimize()`) затирались `META-INF/services/org.junit.platform.engine.TestEngine` (`jqwik` vs `jupiter`), сервисы PITest и `LanguageDriver`. Уже настроено в `vericode-cli/build.gradle.kts:17-22`.
6. **SLF4J конфликт с `spoon-core:11.1.0`:** Spoon тянул `slf4j-api:1.7.36`, что ломало оффлайн-сборку. Закреплено через `resolutionStrategy.force("org.slf4j:slf4j-api:2.0.16")` в `build.gradle.kts:38-40`.
7. **Специфика хост-CLI в хуках:**
   - в Antigravity `hooks.json` события `Stop` и `PreInvocation` должны быть плоскими массивами (не `{"hooks": [...]}`), а `PreInvocation` стреляет на каждом шаге хода с `invocationNum > 1` (в `bin/vericode-hook` стоит гард `int(inv_num) > 1` -> no-op);
   - в OpenCode v2 аргументы инструмента лежат в `output.args` (а не `input.args`), и `throw new Error(...)` обязан стоять вне `try/catch` fail-open блока (`index.js`).
8. **Версии синхронизированы в `0.2.0`:** `build.gradle.kts`, `plugin.json`, `.claude-plugin/plugin.json`, `package.json`, `McpStdioServer.java` и `VericodeCli.java` приведены к единой версии `"0.2.0"`.
9. **Go `-overlay` и песочный `GOCACHE`:** в песочнице `~/.cache/go-build` недоступен на запись (`package testing is not in std`), поэтому `GoToolchainEnv` автоматически перенаправляет `GOCACHE` в `.vericode/cache/go-build` (или `/tmp/vericode-gocache`), а `GoOverlayTestRunner` маскирует существующие `*_test.go` (вкл. `TestMain`) во время `SPEC_COMPILE` / `CONTRACT_PBT` / `MUTATION_GATE` и размаскировывает их в `WIRING_CHECK`.

---

## 8. Что нужно сделать дальше (по приоритету)

1. **Релиз и боевая обкатка `v0.2.0` (Java 17–25 + Go 1.20–1.26+):**
   - Обновить локально установленный плагин (`./bin/vericode setup --host agy`), перезапустить `agy` и погонять `vericode` на реальных Java и Go сервисах (включая монорепо и запуск из `$HOME`).
   - По результатам обкатки собрать реальные шероховатости (в частности `BuildClasspathResolver` на сложном многомодульном Gradle/Lombok, Go-монорепо с `go.work` и удобство `vericode-task`).
   - Мелкий технический долг из ранних `pro`-ревью (не критичен, закрыть в `v0.2.1`):
     - в `vericode-core/src/main/java/io/vericode/core/VericodeEngine.java` и `JavaLanguageDriver.java` — распределить BFS-бюджет `300` директорий по поддеревьям верхнего уровня, чтобы одна огромная папка в `$HOME` (например, `~/Android`) не съедала весь лимит до `~/Source`, и синхронизировать `$HOME`-исключения в `JavaLanguageDriver.SKIPPED_DIRS`;
     - в `bin/vericode-hook` — поддержать одновременное создание `.vericode/specs/<Id>.yaml` и стаба в одном `apply_patch` на свежем проекте (при `VERICODE_ENFORCE_UNINITIALIZED=1`), и в `handle_on_prompt` обновлять `active-workspaces.json` только по флагу фактического `unlocked`, а не при повторном `SPEC_DRAFT`;
     - в `tests/hooks/test_vericode_hook.py` — проверить в тесте реальный формат `active-workspaces.json` (`{real_path: "LOCKED_IMPL"}`), который пишет `SnapshotVault`.
2. **Пост-`v0.2.0` улучшения (`v0.2.x`):**
   - Ступень `3А` кристаллизации: два исполняемых мини-оракула под `jqwik`/`VcCheck` со сжатием контрпримеров (+ опциональный прямой API-вызов второго семейства моделей из демона).
   - `SpecGuard`: проверка конфликтов нового Паспорта с уже залоченными в `locks.json` правилами до кодинга.
   - Фильтр 5 ловушек Spring/Hibernate на тонких адаптерах (`@Transactional` self-invocation, `private`/`final`, `readOnly=true`, `rollbackFor`, `@Retryable + @Transactional`) + `oasdiff` для OpenAPI.
3. **Релиз `v0.3.0`:**
   - Новые языковые драйверы под `LanguageDriver` SPI (Kotlin / TypeScript / Rust / Python).
   - Перехват рантайм-трасс (`ByteBuddy` / Spring AOP) для распутывания старого легаси без тестов.

---

## 9. Полезные команды и ссылки

- **Репозиторий и релизы:** `https://github.com/chebupelka332-pro/vericode`
- **Issues и Milestones:** `gh issue list --repo chebupelka332-pro/vericode`
- **Синхронизация доски GitHub Projects (`Vericode Roadmap`):** `python3 scripts/sync-project-board.py` (при первом запуске убедиться, что у `gh` есть scope `project`: `gh auth refresh -h github.com -s project`)
- **Статус GitHub Actions и релизов:** `gh run list --repo chebupelka332-pro/vericode --limit 5 && gh release list --repo chebupelka332-pro/vericode`
- **Быстро отключить/включить плагин в `agy`:** `agy plugin disable vericode` / `agy plugin enable vericode`
- **Установленный локально плагин:** `~/.gemini/config/plugins/vericode`
- **Документы архитектуры:** `CONCEPT.md`, `docs/specs/2026-12-06-vericode-mvp-design.md`, `docs/plans/2026-12-06-vericode-mvp-plan.md`
