# Технический дизайн: Языковой драйвер Go (`vericode-driver-go`) и мультиязычное обобщение ядра

**Дата:** 2026-12-10  
**Статус:** На утверждении  
**Базовые документы:** [CONCEPT.md](../../CONCEPT.md), [2026-12-06-vericode-mvp-design.md](2026-12-06-vericode-mvp-design.md), [HANDOFF.md](../../HANDOFF.md)

---

## 1. Назначение и замысел (Intent & Why)

Цель — добавить в `Vericode` полноценную поддержку **Go (1.20–1.26+)** в качестве второго языкового драйвера (`vericode-driver-go`) поверх архитектуры «песочных часов», сохранив все ключевые гарантии Java-версии:
- **Нулевое вторжение в целевой проект (`Zero-Dependency Drop-In`):** `go.mod` и `go.sum` проекта не изменяются, сторонние библиотеки (вроде `rapid` или `gremlins`) не добавляются, а в папках пакетов проекта не создаются временные файлы.
- **Идиоматичный Go-код на выходе:** бизнес-капсулы пишутся как обычные чистые функции `func Execute...(cmd Input, port Port) (Output, error)` на структурах по значению, где `nil` разрешён только для стандартного `error`, а внешние эффекты передаются явными Go-интерфейсами.
- **Полный внеполосный контур верификации:** `TAMPER_CHECK` → `AST_PURITY` (`go/ast`) → `SHADOW_COMPILE` & `CONTRACT_PBT` (`go test -overlay` со встроенным генератором и авто-сжатием контрпримеров) → `MUTATION_GATE` (однократная компиляция switch-мутантов через `go test -c -overlay`) → `WIRING_CHECK` (тонкость адаптеров + быстрые существующие `go test` пакета).

Попутно развязываются три оставшиеся Java-специфичные привязки в `vericode-spi`, `vericode-core` и `bin/vericode-hook`, чтобы ядро стало полностью нейтральным к языку.

---

## 2. Цели, антицели и границы

### Цели (Goals)
1. Реализовать модуль `vericode-driver-go`, автоматически подхватываемый через `ServiceLoader<LanguageDriver>` в `vericode-all.jar`.
2. Обобщить `LanguageDriver`, `ProjectWorkspaceManager`, `VericodeEngine` и `bin/vericode-hook` для поддержки языково-специфичных путей харнесов (`.vericode/harnesses/<Id>_check_test.go`), маркеров сборки (`go.mod`, `go.work`) и правил `IDLE`-порога для `.go` файлов.
3. Встроить самодостаточный микро-компонент `vericode-go-helper` на чистой стандартной библиотеке Go (`go/parser`, `go/ast`, `go/printer`, `encoding/json` — 0 внешних модулей), автоматически компилируемый при первом запуске в кэш `~/.local/share/vericode/bin/`.
4. Обеспечить работу теневых проверок, генеративного PBT (с авто-сжатием структур/чисел/слайсов) и мутационного тестирования через `go test -overlay` без записи файлов в исходные пакеты пользователя и с автоматическим fallback для `GOCACHE` внутри изолированных песочниц.
5. Поддержать как одиночные Go-модули (`go.mod`), так и мультимодульные `go.work` / мультирепозиторные воркспейсы и сессии из `$HOME`.
6. Покрыть новый драйвер модульными тестами и сквозным E2E-тестом `GoEndToEndWorkflowIT` поверх реального `bin/vericode mcp` + `vericode-all.jar`.

### Вне рамок этой итерации (Non-Goals)
- Поддержка Cgo-зависимостей, требующих нестандартных системных C-компиляторов при отключённом `CGO_ENABLED`.
- Динамический перехват трафика работающего Go-бинарника (eBPF / HTTP replay для старого легаси без тестов).
- Формальная верификация конкурентных горутин/каналов: внутри чистых капсул горутины и каналы запрещены (`VC-PURE-03`), конкурентная оркестрация остаётся в тонкой инфраструктурной оболочке.

### Антицели (Anti-Goals)
- Добавление любых зависимостей в `go.mod` / `go.sum` пользовательского проекта или запуск `go get` в сеть.
- Создание временных `*_test.go` файлов напрямую в директориях исходного кода пользователя (риск попадания мусора в `git status` при сбое процесса — используем строго `go test -overlay`).
- Зависимость от предустановленных сторонних CLI-линтеров или мутаторов (`golangci-lint`, `go-mutesting`, `gremlins`).

---

## 3. Ограничения (Constraints)

- **Требования к окружению:** установленный `go` версии **1.20+** в `PATH` (или `$GOROOT/bin/go`, `/usr/local/go/bin/go`) для работы `vericode-driver-go`; сам движок `vericode` по-прежнему работает на **JDK 21+**.
- **Работа в песочнице без доступа к `~/.cache/go-build` [Решение архитектора]:** перед вызовом `go build` / `go test` драйвер проверяет доступность текущего `go env GOCACHE` на запись; если директория недоступна (типично для агентских песочниц, где `go test` иначе падает с `package testing is not in std`), драйвер автоматически выставляет `GOCACHE=<workspace>/.vericode/cache/go-build` (и `GOPATH=<workspace>/.vericode/cache/gopath` при необходимости, сохраняя read-only доступ к системному `GOMODCACHE`, если он задан и читаем).
- **Бюджет латентности:**
  - Холодная однократная сборка `vericode-go-helper`: `< 1 сек` (далее берётся из кэша за `0 мс`).
  - `AST_PURITY` + индексация пакета: `< 100 мс`.
  - `SHADOW_COMPILE` + `CONTRACT_PBT` (500 прогонов): `< 1.5 сек`.
  - `MUTATION_GATE` (одна компиляция `go test -c -overlay` + прогон 20–50 мутантов): `< 3 сек`.

---

## 4. Рассмотренные подходы и принятые решения (Approaches)

1. **Идиома бизнес-капсул в Go (выбрано автором проекта — Вариант А):**
   - *Отклонено (Вариант Б):* кастомная дженерик-монада `Result[T, E]` с полным запретом `error` и `nil` — делает сгенерированный код чужеродным для Go-команд.
   - **Выбрано (Вариант А):** чистая функция пакета `func Execute...(cmd Input, port Port) (Output, error)` на структурах по значению. Литерал `nil` разрешён строго для возврата нулевой ошибки (`return out, nil`) и проверок `err != nil` / `err == nil` (и проверок пустых слайсов/мап). Внешние эффекты передаются обычными Go-интерфейсами в параметрах функции.

2. **Архитектура парсера, PBT и мутатора (выбрано автором проекта — Подход 1):**
   - *Отклонено (Подход 2):* парсинг Go на Java через ANTLR4 / Tree-sitter — отставание от синтаксиса Go 1.23–1.26, отсутствие `go/printer` для точной кодогенерации стабов и мутантов.
   - *Отклонено (Подход 3):* вызов внешних `gremlins` / `go-mutesting` + `rapid` — требует сети и модификации `go.mod`.
   - **Выбрано (Подход 1):** модуль `vericode-driver-go` на Java + встроенный микро-бинарник `vericode-go-helper` на чистом Go `std` (`go/parser`, `go/ast`, `go/printer`) + виртуальная подмена файлов через `go test -overlay` + switch-диспетчеризация мутантов в одном скомпилированном тестовом бинарнике (`go test -c -overlay`).

---

## 5. Детальная архитектура изменений

### 5.1. Мультиязычное обобщение `vericode-spi`, `vericode-core` и `bin/vericode-hook`

1. **`LanguageDriver` (`vericode-spi`) [Решение архитектора]:**
   Добавляются три `default`-метода (обратно совместимых с `JavaLanguageDriver`):
   ```java
   default String harnessRelativePath(String capsuleId) {
       return ".vericode/harnesses/" + capsuleId + "Check.java";
   }

   default VericodeConfig defaultConfig(ProjectMode mode) {
       VericodeConfig d = VericodeConfig.defaults();
       return new VericodeConfig(mode, d.sourceRoots(), d.testSourceRoot(),
               d.maxVerifyAttempts(), d.idleEditMaxLines(), d.blockIdleBranching(),
               d.allowBoundaryNullable(), d.mutationThreshold(), d.exportJUnitTests());
   }

   default int workspacePriority(Path workspaceRoot) {
       return supportsWorkspace(workspaceRoot) ? 50 : 0;
   }
   ```
   - `workspacePriority` решает конфликт смешанных репозиториев: явный корневой дескриптор сборки (`go.mod` для Go, `pom.xml`/`build.gradle*` для Java) даёт приоритет `100`, а эвристический поиск отдельных `.java`-файлов без сборщика — `10` (при равенстве — детерминированная сортировка по `languageId()`).
   - В `GoLanguageDriver`:
     - `languageId()` возвращает `"go"`;
     - `harnessRelativePath(capsuleId)` возвращает `".vericode/harnesses/" + capsuleId + "_check_test.go"` (прямое совпадение с `<CapsuleId>` исключает неоднозначность маппинга `capsuleId <-> filename` в хуке и движке);
     - `defaultConfig(mode)` задаёт `sourceRoots = List.of(".")`, `testSourceRoot = "."`.

2. **`ProjectWorkspaceManager`, `SqliteGraphStore` и `VericodeEngine` (`vericode-core`) [Решение архитектора]:**
   - `initIfMissing(workspaceRoot, driver)` / `initWorkspace(workspaceRoot, mode, driver)` записывает `driver.defaultConfig(mode)` при первичном создании `.vericode/config.json`.
   - `lockSpec` и `verify` получают путь к харнесу через `driver.harnessRelativePath(capsuleId)` (а в `verifyAll` используется `LockedCapsuleEntry.harnessPath()`).
   - В `SqliteGraphStore` привязка Паспорта к узлу графа дополняется поиском по паре `(file_path == spec.targetClass(), name == spec.entryMethod())`, так как в Go `targetClass` хранит относительный путь к `.go`-файлу капсулы.
   - **Модель `go.work` и мультирепо:** единицей Go-воркспейса является директория с `go.mod` (`supportsWorkspace` проверяет наличие файла `go.mod` и `dir != user.home`). Папка, содержащая только `go.work` без корневого `go.mod`, трактуется как зонтичная: `supportsWorkspace` возвращает `false`, а `VericodeEngine.discoverChildWorkspaces` автоматически находит все дочерние Go-модули с `go.mod`. При запуске `go test`/`go build` переменная `GOWORK` остаётся в стандартном режиме Go, чтобы локальные `use`-директивы `go.work` штатно резолвились компилятором.

3. **`bin/vericode-hook`, `AGENTS.md` и `skills/vericode-task/SKILL.md`:**
   - В `_BUILD_MARKERS` добавляется **только `"go.mod"`** (`"go.work"` намеренно не добавляется, чтобы осиротевший `.vericode/` в зонтичном `go.work`-корне не перехватывал дочерние Go-модули).
   - `_detect_spec_draft_target` и `_extract_draft_capsule_id` распознают как `<CapsuleId>Check.java`, так и `<CapsuleId>_check_test.go`.
   - В фазе `IDLE` (`Rule B` и shell-защита при `idleEditMaxLines == 0`) контроль исходников распространяется на `.go`-файлы (исключая `*_test.go`).
   - Проверка `blockIdleBranching` для `.go`-файлов ищет `\b(?:if|switch|for|select)\b` после очистки комментариев (`//...`, `/*...*/`) и строковых литералов.

---

### 5.2. Формат Паспорта и Харнеса для Go

#### Пример `.vericode/specs/RefundOrder.yaml` (схема `PassportSpec` не меняется):
```yaml
capsule: RefundOrder
targetClass: internal/billing/refund_capsule.go
entryMethod: ExecuteRefund
intent: "Частичный возврат оплаченного заказа с учётом бонусных баллов"

signature:
  input: RefundCommand
  output: RefundReceipt
  errors: error

effects:
  - port: OrderPort
    methods: [FindByID, SaveRefund]
  - port: ClockPort
    methods: [Now]

rules:
  - id: R1
    text: "Денежный возврат не может превышать реально оплаченную деньгами сумму (Total - PaidByBonus)."
  - id: R2
    text: "При сумме возврата <= 0 или отсутствии заказа возвращается ошибка, а SaveRefund не вызывается."

examples:
  - id: EX1
    description: "Возврат сверх денежной части отклоняется"
    given:
      cmd: { OrderID: "ord-1", Amount: 600 }
      storedOrder: { ID: "ord-1", Total: 1000, PaidByBonus: 500 }
    expect:
      err: "ErrExceedsCashPaid"
      calledEffects: ["OrderPort.FindByID"]
```
- В Go `targetClass` указывает относительный путь к `.go`-файлу капсулы от корня Go-модуля (допускается также формат `internal/billing` если имя файла совпадает, но канонический формат — точный путь к файлу `internal/billing/refund_capsule.go`).

#### Формат теневого харнеса `.vericode/harnesses/RefundOrder_check_test.go`:
- Пишется в **том же `package <pkg>`**, что и файл капсулы (подставляется виртуально в директорию пакета через `go test -overlay`).
- Каждое правило `R1..Rn` из `YAML` связывается с тестовой функцией директивой в комментарии `//vericode:rule R1` (также поддерживается `// @ChecksRule("R1")`) либо вызовом встроенного раннера `vcForAll(t, "R1", ...)`:
```go
package billing

import "testing"

//vericode:rule R1
func TestRuleR1_CashLimitProperty(t *testing.T) {
    vcForAll(t, "R1", func(c *VcCheck, in struct {
        Total       int64
        PaidByBonus int64
        Refund      int64
    }) {
        // c.Fatalf(...) / c.Assert(...) не убивает внешний testing.T во время shrinking
    })
}
```
- **Встроенный микро-рантайм `vc_vericode_runtime_test.go` и изоляция от старых `*_test.go` [Решение архитектора]:**  
  - При теневых прогонах (`SPEC_COMPILE`, `STUB_FAILURE_GATE`, `CONTRACT_PBT`, `MUTATION_GATE`) все уже существующие в целевом пакете файлы `*_test.go` временно маскируются в `overlay.json` пустым файлом-заглушкой `package <pkg>` — это исключает влияние чужих `TestMain`/`init()` на проверку пустого стаба и мутаций (при этом в фазе `WIRING` `go test -short ./<pkgDir>` запускается уже без маски по всем тестам пакета).
  - Виртуальный `vc_vericode_runtime_test.go` предоставляет изолированный контекст `VcCheck` в `vcForAll[T any](t *testing.T, ruleID string, fn func(c *VcCheck, in T))`: провал итерации фиксируется через внутренний `panic(vcFailure)` + `recover()` без преждевременного `runtime.Goexit()` и без порчи флага `t.Failed()` на внешнем `*testing.T`. Только после завершения авто-shrinking рантайм один раз печатает `VERICODE_FAIL_JSON:{"ruleId":"R1","counterexample":{...},"message":"..."}` и вызывает `t.Fatalf(...)`.
  - Обычные детерминированные функции `func Test...(t *testing.T)` с `t.Fatalf`/`t.Errorf` и маркером `//vericode:rule R2` также полностью поддерживаются.

---

### 5.3. Правила «Клетки чистоты» для Go (`vericode-go-helper check-purity`)

Анализатор на `go/ast` + `go/types` (с локальным резолвером пакетов внутри текущего `go.mod` по префиксу `module` на диске за миллисекунды без вызова `go list`) разбирает файл капсулы (`targetClass`), соседние файлы пакета и импортируемые внутренние пакеты модуля (`internal/ports`, `internal/domain`) и проверяет:

| Код правила | Что запрещено в файле Go-капсулы | Обоснование для Go и LLM |
| :--- | :--- | :--- |
| `VC-PURE-01` | Пакетные переменные `var` (кроме неизменяемых sentinel-ошибок `var ErrX = errors.New(...)`), запись в глобальные переменные, методы с pointer-receiver `(s *State)` в файле капсулы (разрешены пакетные функции и методы на value-receiver `(c Capsule)` / структуры зависимостей по значению `Deps`), а также передача доменных `struct` по указателю `*MyStruct` в параметрах `entryMethod` | Исключает скрытое разделяемое состояние и мутации входных данных по указателю |
| `VC-PURE-02` | Использование идентификатора `nil`, **кроме**: (а) последнего возвращаемого значения `error` (`return res, nil`), (б) нулевых слайсов/мап в ошибочном возврате (`return nil, err`, где ошибка не `nil`), (в) сравнений `x == nil` / `x != nil` | Разрешает идиоматичные `return out, nil` и `return nil, ErrInvalid`, но блокирует возврат `(nil, nil)` и `nil`-указатели |
| `VC-PURE-03` | Импорты и вызовы недетерминированного окружения, I/O и конкурентности: `os`, `io`, `bufio`, `net`, `net/http`, `database/sql`, `os/exec`, `syscall`, `unsafe`, `reflect`, `sync`, `sync/atomic`, `math/rand*`, `crypto/rand`, `time.Now`, `time.Since`, `time.Until`, `time.Sleep`, запуск горутин (`go f()`), операции с каналами (`ch <-`, `<-ch`, `make(chan ...)`) | Гарантирует 100% детерминизм и отсутствие скрытого ввода-вывода |
| `VC-PURE-04` | Импорты инфраструктурных фреймворков и драйверов БД/сети (`gorm.io/*`, `github.com/gin-gonic/*`, `github.com/labstack/echo/*`, `github.com/gofiber/*`, `github.com/jackc/*`, `github.com/lib/pq`, `github.com/redis/*`, `google.golang.org/grpc*`) | Удерживает чистую границу домена и адаптеров |
| `VC-PURE-05` | Вызовы методов на интерфейсных параметрах (или полях value-структуры портов), чей тип интерфейса (`Port` или `pkg.Port`) и имя метода **не объявлены в секции `effects:`** Паспорта `YAML` | Механический контроль всех внешних сайд-эффектов капсулы |
| `VC-ANTI-01` | Директивы `//nolint`, вызовы `recover()`, игнорирование возврата вызова функции через `_ = fn(...)` / `..., _ = fn(...)` (при этом `_, ok := m[k]`, `_, ok := x.(T)` и `for _, v := range` разрешены), а в харнесе — `t.Skip*` и функции без `t.Error*`/`t.Fatal*`/`vcForAll` | Блокирует обход проверок и проглатывание ошибок |

---

### 5.4. Каскад верификации в `GoLanguageDriver`

1. **`validateAndCompileSpec` (при вызове `vericode_lock_spec`):**
   - Проверяет существование файла `targetClass` (или заготовки сигнатуры), парсит его и проверяет наличие `entryMethod`.
   - Запускает `vericode-go-helper check-harness` (проверка покрытия всех `R1..Rn` директивами `//vericode:rule` / `vcForAll` без `t.Skip*`).
   - Компилирует пакет вместе с `<Id>_check_test.go` и `vc_vericode_runtime_test.go` через `go test -c -overlay ...` (`SPEC_COMPILE`).
   - **`STUB_FAILURE_GATE`:** через `vericode-go-helper gen-stub` генерирует два вырожденных варианта тела `entryMethod` (сохраняя все `type` и `var Err*` в файле капсулы!):
     1. тело с `panic("vericode_stub")`;
     2. тело с возвратом нулевых значений `var z Out; return z, errors.New("vericode_stub")` (и вариант `return z, nil`, если функция возвращает `error`).
     Харнес обязан упасть на вырожденных стабах (иначе спека отклоняется как пустая!).
   - Возвращает `SpecValidationResult(PASSED, ..., targetClassRelativePath, resolvedProtectedPaths)` — в `resolvedProtectedPaths` включаются другие `.go` файлы пакета, объявляющие типы из `signature`/`effects`, и существующие `*_test.go` этого пакета!

2. **`runVerification` (при вызове `vericode_verify`):**
   - **Шаг 1 (`AST_PURITY`):** `vericode-go-helper check-purity` (`VC-PURE-01..05` + `VC-ANTI-01`).
   - **Шаг 2 (`SHADOW_COMPILE`) + Шаг 3 (`CONTRACT_PBT`):** компиляция тестового бинарника пакета `go test -c -overlay ... -o .vericode/cache/go/<Id>.test ./<pkgDir>` и запуск с `-test.v` и `VERICODE_PBT_TRIES=500`. При ошибке компиляции парсятся строки `file.go:line:col: msg` в `ViolationItem`; при падении теста извлекается `ruleId` и сжатый контрпример из `VERICODE_FAIL_JSON`.
   - **Шаг 4 (`MUTATION_GATE`):**
     - `vericode-go-helper gen-mutants` строит типобезопасный мутированный исходник капсулы (мутации применяются строго внутри тел функций `FuncDecl.Body`, исключая `const` и длины массивов: инверсия булевых условий `if __vcCond("M1", cond)`, сравнения `>`↔`>=`, `<`↔`<=`, `==`↔`!=`, логические `&&`↔`||` и `!`, числовая арифметика `-`/`*`/`/` и проверенный через `go/types` числовой `+`, булевы литералы, а также все не-`nil` возвраты ошибки `return ..., errExpr` → `return ..., nil` в функциях с последним типом возврата `error` как `isErrorReturn: true`).
     - Если сгенерировано `0` мутантов (`mutantsTotal == 0`), `MUTATION_GATE` завершается со статусом `FAILED` (`NO_MUTATIONS_GENERATED`), как и в Java-драйвере.
     - Компилируется **один** бинарник `go test -c -overlay mut_overlay.json -o .vericode/cache/go/<Id>_mut.test ./<pkgDir>`.
     - Для каждого мутанта `1..N` запускается `<Id>_mut.test` с `VERICODE_MUTANT_ID=<i>` и `VERICODE_PBT_TRIES=50` (таймаут 5 сек на мутант; таймаут засчитывается как `KILLED`).
     - Проверяется `killed / total >= config.mutationThreshold()` (по умолчанию `>= 85%`) **И** `0` выживших мутантов с `isErrorReturn == true`. Выжившие мутанты возвращаются агенту с точной строкой и описанием мутации.

3. **`runWiringCheck` (при вызове `vericode_wire_check`):**
   - `vericode-go-helper check-wiring` проверяет все функции вне файла капсулы, вызывающие `entryMethod`: отсутствие циклов `for`/`range` и цикломатическая сложность `<= 4`.
   - Полная компиляция Go-модуля (`go build ./...`).
   - Запуск существующих быстрых юнит-тестов затронутого пакета (`go test -short ./<pkgDir>`).
   - Если в `config.json` включён `exportJUnitTests: true` (флаг экспорта нативных тестов в репо), экспортирует чистый zero-dependency тест примеров `<capsule_snake>_examples_test.go` в пакет проекта.

---

### 5.5. Структура новых файлов в репозитории `Vericode`

```text
vericode/
├── settings.gradle.kts                  # + include("vericode-driver-go")
├── vericode-cli/build.gradle.kts        # + runtimeOnly/testImplementation(project(":vericode-driver-go"))
├── vericode-driver-go/
│   ├── build.gradle.kts
│   └── src/
│       ├── main/
│       │   ├── java/io/vericode/go/
│       │   │   ├── GoLanguageDriver.java
│       │   │   ├── GoHelperLauncher.java
│       │   │   ├── GoOverlayTestRunner.java
│       │   │   └── GoMutationRunner.java
│       │   └── resources/
│       │       ├── META-INF/services/io.vericode.spi.LanguageDriver
│       │       └── go-helper/
│       │           ├── main.go          # AST indexer, purity/harness/wiring checker, stub & switch-mutant generator
│       │           └── runtime_test.go.tmpl # Встраиваемый через -overlay PBT + auto-shrinking рантайм
│       └── test/java/io/vericode/go/
│           └── GoLanguageDriverTest.java
└── vericode-cli/src/test/java/io/vericode/e2e/
    └── GoEndToEndWorkflowIT.java        # Полный E2E через реальный bin/vericode mcp + vericode-all.jar на Go-проекте
```

---

## 6. Что остаётся на усмотрение разработчика при реализации (Left to Builder)

- Внутренняя декомпозиция функций внутри `go-helper/main.go` (единый файл или 2–3 файла в ресурсной папке `go-helper/`).
- Точные эвристики распознавания популярных HTTP-роутеров Go (`net/http`, `chi`, `gin`, `echo`, `fiber`) при извлечении узлов `ENDPOINT` в AST-графе.
- Детали алгоритма рефлексивного сжатия (`shrinking`) полей структур в `runtime_test.go.tmpl` (при условии детерминированного воспроизведения по фиксированному seed и выдачи валидного `VERICODE_FAIL_JSON`).
