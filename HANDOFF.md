# HANDOFF — Vericode

**Снимок состояния:** 2026-12-07 | **Ветка:** `main` (`73aa51d`, синхронизирована с `origin/main`) | **Теги релизов:** `v0.1.0`, `v0.1.1`, `v0.1.2` | **Активные worktrees:** нет (`git status` чист)

---

## 1. Контекст и цель проекта

**Vericode** (`https://github.com/chebupelka332-pro/vericode`, лицензия `MIT`) — локальный графово-верификационный движок и мульти-клиентный плагин для терминальных ИИ-агентов (`Claude Code`, `OpenAI Codex CLI`, `OpenCode`, `Antigravity CLI`).

Цель — максимально забрать у разработчика написание и построчное ревью Java-бизнес-кода без изобретения нового языка программирования и без тяжёлой облачной инфраструктуры. Человек работает с короткими `YAML`-паспортами и 2–5 спорными примерами, а агент пишет чистую бизнес-капсулу под внеполосным контролем (`AST Purity` → `jqwik` PBT → байткодные мутации `PITest`).

### Ключевые утверждённые пользователем решения
- **Интеграция с целевым проектом (Вариант Б — Теневой раннер):** полная нулевая интрузивность — `pom.xml` и `build.gradle*` целевых проектов не трогаются; компиляция, `Spoon`, `jqwik` и `PITest` крутятся в изолированной папке `.vericode/cache/` движка.
- **Формат Паспорта (Вариант 2В — Двухслойный):** человекочитаемый языково-независимый `.vericode/specs/<Id>.yaml` + теневая Java-проекция `.vericode/harnesses/<Id>Check.java` с обязательной трассировкой `@ChecksRule("R1")`, запираемые общим SHA-256 слепком во внешнем XDG Vault (`~/.local/share/vericode/vault/`).
- **Кристаллизация ТЗ (Вариант 3В):** в `v0.1` — языково-независимая перекрёстная JSON-матрица двух субагентов (`vericode_diff_matrix`); в `v0.2` — расширение до двух исполняемых мини-оракулов под `jqwik` со сжатием контрпримеров.
- **Граф навигации (Вариант 4А):** встроенный `SQLite` (`.vericode/index.db`) + инкрементальный AST-индексатор на `Spoon`.
- **Порог мелких правок в `IDLE`:** параметризуемый в `.vericode/config.json` (`idleEditMaxLines`: `20` по умолчанию, `0` — жёсткий блок до Паспорта, `-1` — без лимита; `blockIdleBranching: true`).
- **Универсальность «песочных часов»:** единое ядро и мульти-CLI плагин сверху (`Claude Code`, `Codex`, `OpenCode`, `Antigravity`), сменный `LanguageDriver` SPI снизу (сейчас реализован **только Java 17–25**; Kotlin/TS/Go/Rust/Python — в `v0.3+`).
- **Репозиторий:** один публичный монорепозиторий `chebupelka332-pro/vericode` с корневыми манифестами плагина и GitHub Releases; исходные исследовательские PDF и `my-view.md` оставлены локально в `.gitignore`.

---

## 2. Что уже сделано

| Компонент / артефакт | Статус | Детали |
|---|---|---|
| Концепция, дизайн-спека и план MVP | готов | `CONCEPT.md`, `docs/specs/2026-12-06-vericode-mvp-design.md`, `docs/plans/2026-12-06-vericode-mvp-plan.md` |
| `vericode-spi` (модели, YAML IO, `LanguageDriver`, `@ChecksRule`) | готов | `vericode-spi/src/main/java/io/vericode/spi/` |
| `vericode-core` (SQLite-граф, Zero-Trust Vault, MatrixDiffer, Evidence Card, `VericodeEngine`) | готов | `vericode-core/src/main/java/io/vericode/core/` |
| `vericode-driver-java` (Classpath, Spoon Indexer & Purity Guard, Shadow Compiler, Stub Gate, `jqwik`, `PITest`, `FastHostTestRunner`, `JUnit5ExampleExporter`) | готов | `vericode-driver-java/src/main/java/io/vericode/java/` |
| `vericode-cli` (Stdio MCP-сервер 7 тулов, Picocli CLI, `HostSetupInstaller`, E2E-тест `EndToEndWorkflowIT`) | готов | `vericode-cli/src/main/java/io/vericode/cli/`, `vericode-cli/build/libs/vericode-all.jar` (35 MB) |
| Мульти-CLI плагин и `<10ms` хук (`Claude Code`, `Codex`, `OpenCode`, `Antigravity`) | готов | `bin/vericode`, `bin/vericode-hook`, `plugin.json`, `hooks.json`, `mcp_config.json`, `.mcp.json`, `.claude-plugin/`, `hooks/`, `index.js`, `codex/`, `skills/`, `AGENTS.md` |
| Тесты | готовы | 72+ Java-теста (вкл. `EndToEndWorkflowIT` поверх реального `bin/vericode mcp` + `vericode-all.jar`) и 20/20 Python-тестов `tests/hooks/test_vericode_hook.py` |
| GitHub репозиторий, CI и релизы `v0.1.0`..`v0.1.2` | готов | `.github/workflows/ci.yml`, `.github/workflows/release.yml`, `README.md`, `CONTRIBUTING.md`, `LICENSE` |
| Локальная установка в Antigravity CLI | готов | Установлено в `~/.gemini/config/plugins/vericode` (`agy plugin list` -> `vericode (enabled, 0.1.0)`), обновлено на `v0.1.2` |
| Мультирепо / `$HOME` / `SPEC_DRAFT` хотфикс (`v0.1.1`–`v0.1.2`) | готов | Исправлено после первой боевой обкатки на `/home/chebupelka/Source/shift-app` (`shift-profile/service`) |
| `v0.2.0`: языковой драйвер для **Go** (`vericode-driver-go`) | план готов | Утверждён дизайн `docs/specs/2026-12-10-vericode-go-driver-design.md`, составлен план реализации из 5 задач `docs/plans/2026-12-10-vericode-go-driver-plan.md`; ждёт выбора режима запуска |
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
- Коммиты в стиле Conventional Commits (`feat:`, `fix:`, `docs:`, `ci:`), без `Co-Authored-By` и подобных трейлеров.
- Исходные файлы `Автономные AI-харнесы для Java-бэкендов.pdf`, `Верифицируемый Язык Программирования для LLM.pdf`, `my-view.md` и `.obsidian/` остаются только локально (уже в `.gitignore`).
- Не коммитить `.jqwik-database` и `__pycache__/` (добавлены в `.gitignore`).
- По ходу диалога в этом репозитории **непрерывно актуализировать `HANDOFF.md`** при любых значимых изменениях состояния, решений, коммитов, релизов, граблей или планов (закреплено правилом №4 в `AGENTS.md`).

---

## 5. Окружение

- **ОС и железо:** Linux, 15 GiB RAM (доступно обычно 3–5 GiB; параллельные тяжёлые JVM-сборки легко упираются в память — сериализовать билды).
- **JDK:** системный `java` в `PATH` — OpenJDK 25.0.5, но проект собирается под **Java 21 LTS**: `/usr/lib/jvm/java-21-temurin-jdk` (`JAVA_HOME=/usr/lib/jvm/java-21-temurin-jdk`).
- **Gradle:** использовать `./gradlew` (Gradle 8.14.4). Системный `/var/lib/snapd/snap/bin/gradle` в песочнице не работает; `mvn` на машине не установлен (`which: no mvn`).
- **Python / Node:** Python `3.15.2`, Node `v22.19.0`.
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
8. **Внимание к версии в `build.gradle.kts:7` и `plugin.json:3`:** в коде сейчас всё ещё прописана строка `"0.1.0"`, хотя Git-теги уже дошли до `v0.1.2`. При следующем минорном релизе (`v0.2.0`) стоит синхронизировать `version` в `build.gradle.kts`, `plugin.json`, `.claude-plugin/plugin.json`, `package.json`, `McpStdioServer.java` и `VericodeCli.java`.

---

## 8. Что нужно сделать дальше (по приоритету)

1. **Боевая обкатка `v0.1.2` в реальной работе (`shift-app` / Spring-сервисы):**
   - Пользователь перезапустит `agy` (чтобы подхватился свежий `vericode-all.jar` и обновлённые правила) и погоняет `vericode` на реальных задачах из корня `shift-app` и `$HOME`.
   - По результатам обкатки собрать реальные шероховатости (особенно `BuildClasspathResolver` на сложном многомодульном Gradle/Lombok и удобство `vericode-task`).
   - Мелкий технический долг из последнего `pro`-ревью (не критичен, можно закрыть заодно):
     - в `vericode-core/src/main/java/io/vericode/core/VericodeEngine.java` и `JavaLanguageDriver.java` — распределить BFS-бюджет `300` директорий по поддеревьям верхнего уровня, чтобы одна огромная папка в `$HOME` (например, `~/Android`) не съедала весь лимит до `~/Source`, и синхронизировать `$HOME`-исключения в `JavaLanguageDriver.SKIPPED_DIRS`;
     - в `bin/vericode-hook` — поддержать одновременное создание `.vericode/specs/<Id>.yaml` и `.java`-стаба в одном `apply_patch` на свежем проекте (при `VERICODE_ENFORCE_UNINITIALIZED=1`), и в `handle_on_prompt` обновлять `active-workspaces.json` только по флагу фактического `unlocked`, а не при повторном `SPEC_DRAFT`;
     - в `tests/hooks/test_vericode_hook.py` — проверить в тесте реальный формат `active-workspaces.json` (`{real_path: "LOCKED_IMPL"}`), который пишет `SnapshotVault`.
2. **Проектирование и реализация `v0.2.0`:**
   - Ступень `3А` кристаллизации: два исполняемых мини-оракула под `jqwik` со сжатием контрпримеров (+ опциональный прямой API-вызов второго семейства моделей из демона).
   - `SpecGuard`: проверка конфликтов нового Паспорта с уже залоченными в `locks.json` правилами до кодинга.
   - Фильтр 5 ловушек Spring/Hibernate на тонких адаптерах (`@Transactional` self-invocation, `private`/`final`, `readOnly=true`, `rollbackFor`, `@Retryable + @Transactional`) + `oasdiff` для OpenAPI.
   - Синхронизация версий (`0.2.0`) во всех манифестах и сборке.
3. **Релиз `v0.3.0`:**
   - Второй языковой драйвер под `LanguageDriver` SPI (Kotlin или TypeScript).
   - Перехват рантайм-трасс (`ByteBuddy` / Spring AOP) для распутывания старого легаси без тестов.

---

## 9. Полезные команды и ссылки

- **Репозиторий и релизы:** `https://github.com/chebupelka332-pro/vericode`
- **Статус GitHub Actions и релизов:** `gh run list --repo chebupelka332-pro/vericode --limit 5 && gh release list --repo chebupelka332-pro/vericode`
- **Быстро отключить/включить плагин в `agy`:** `agy plugin disable vericode` / `agy plugin enable vericode`
- **Установленный локально плагин:** `~/.gemini/config/plugins/vericode`
- **Документы архитектуры:** `CONCEPT.md`, `docs/specs/2026-12-06-vericode-mvp-design.md`, `docs/plans/2026-12-06-vericode-mvp-plan.md`
