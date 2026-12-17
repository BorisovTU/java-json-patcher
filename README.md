# java-json-patcher

AST-aware, transactional JSON patch engine for Java projects (Java 21–25), build files (Maven / Gradle), and configuration formats (JSON, YAML, TOML, XML, Properties, CSV, SQL, Text). Designed for AI agents and automated refactoring pipelines.

## Key Features

- **Transactional Workspace (`ProjectWorkspace`)**: stages all file edits/moves/deletes in memory, preserves BOM (`UTF-8`, `UTF-16BE`, `UTF-16LE`), line endings (`LF`/`CRLF`), and custom charsets, creates optional backups (`--backup` / `--backup-dir`), and rolls back cleanly on error or verification failure.
- **AST-based Java Editing (`JavaParser` + `SymbolSolver`)**:
  - Full CRUD for types (`class`, `interface`, `record`, `enum`, `@interface`), imports (including Java 25 `import module`), fields, record components, enum constants, annotation members, initializers, constructors (regular & compact), methods, parameters (including receiver parameters), comments (Javadoc, Java 23+ Markdown `///`, line, block), statements (including try-with-resources & switch expressions), local variables, catch clauses, switch entries (with `when` guards), lambdas, and local types.
  - Project-wide reference updates on type, package, method (including `defaultArgs`), field, enum constant, and record component renames, plus scoped renaming of method parameter, catch variable, and local variable usages.
  - Optional formatting preservation via `LexicalPreservingPrinter` (`--preserve-formatting` or per-document/per-operation `preserveFormatting`) with AST equivalence verification and automatic fallback.
- **Structured Config & Build Processors**:
  - `JSON_FILE` (dot-path / JSON Pointer `set`, `merge`, `appendToList`, `remove`, `prettyPrint`)
  - `YAML_FILE` (comment-preserving SnakeYAML, multi-document `---` support via `documentIndex`, JSON Pointer unescaping, `allowDuplicates`)
  - `TOML_FILE` (sections, `[[array_of_tables]]`, quoted keys, multiline strings/arrays, inline comment preservation)
  - `XML_FILE` (XXE-hardened DOM + XPath + namespace support)
  - `PROPERTIES_FILE` (comment-preserving, multiline continuations, escaped keys)
  - `CSV_FILE` (RFC 4180 parsing, custom delimiter, column/row operations)
  - `SQL_FILE` & `TEXT_FILE` (literal/regex replacements, lookaround-safe nth occurrence, line insertions/removals)
  - `MAVEN_PROJECT` (`pom.xml` CRUD, XXE-hardened, classifier/type-aware dependency matching, `parent`, `repositories`, `dependencyManagement`, `plugins`, `modules`, `properties`)
  - `GRADLE_PROJECT` (Kotlin & Groovy DSL, comment/string-aware block parsing, comment-preserving `gradle.properties`)
  - `JAVA_MODULE` (`module-info.java`), `JAVA_PACKAGE_INFO` (`package-info.java`), `JAVA_PACKAGE`, `FILE_MOVE`, `FILE_COPY`.
- **Fail-fast Validation & Schema Export**:
  - Strict validation of top-level keys, nested spec object keys, required fields, and enum values (`--validate-only`).
  - Built-in JSON Schema Draft 2020-12 export (`--print-schema`) for LLM tool definitions and IDE autocompletion.

## Build

Requires JDK 21+:

```bash
./mvnw clean package
```

This builds a self-contained executable fat JAR at `target/java-json-patcher-1.0-SNAPSHOT.jar`.

## CLI Usage

```bash
java -jar target/java-json-patcher-1.0-SNAPSHOT.jar --project <path> --patch <patch.json|-> [options]
```

### Options

| Flag | Description |
|------|-------------|
| `-p, --project <path>` | Root directory of target project (required unless `--list-files`, `--validate-only`, or `--print-schema`) |
| `-f, --patch <file.json\|->` | Path to JSON patch file, or `-` to read JSON patch from `stdin` |
| `--dry-run` | Validate and simulate changes without writing to disk |
| `--diff` | Print unified diff of planned or applied changes |
| `--backup` | Create `.bak` copies next to modified/deleted files |
| `--backup-dir <dir>` | Write `.bak` copies into a dedicated directory (implies `--backup`) |
| `--list-files` | List all files affected by the patch and exit |
| `--validate-only` | Validate patch JSON structure and payloads without accessing project files |
| `--print-schema` | Print JSON Schema (Draft 2020-12) for patch documents and exit |
| `--preserve-formatting` | Enable `LexicalPreservingPrinter` by default for Java operations |
| `-cp, --classpath <paths>` | Extra JARs or class directories for `SymbolSolver` (OS path separator; supports `dir/*`) |
| `--encoding <charset>` | Default charset for files without BOM (default: `UTF-8`) |
| `--verify-cmd <command>` | Shell command to run after commit; automatically rolls back on non-zero exit or timeout |
| `--verify-timeout <sec>` | Timeout for `--verify-cmd` in seconds (`0` = no limit, default: `300`) |
| `--json` | Emit machine-readable JSON output (including structured `verification` details on failure) |
| `--java-level <LEVEL>` | JavaParser language level (default: `JAVA_25`) |
| `-v, --version` | Print application version and exit |
| `-h, --help` | Print CLI help and exit |

### Example Patch

```json
{
  "schemaVersion": "1.0",
  "preserveFormatting": true,
  "changes": [
    {
      "id": "update-config",
      "action": "MODIFY",
      "targetType": "JSON_FILE",
      "filePath": "config/settings.json",
      "payload": {
        "set": { "service.timeoutMs": 5000 },
        "appendToList": { "features": ["metrics"] }
      }
    },
    {
      "id": "rename-method",
      "action": "MODIFY",
      "targetType": "JAVA_METHOD",
      "filePath": "src/main/java/com/example/OrderService.java",
      "target": { "enclosingType": "OrderService", "name": "process", "signature": "(String)" },
      "payload": {
        "newName": "processOrder",
        "parameters": [
          { "type": "String", "name": "orderId" },
          { "type": "boolean", "name": "dryRun" }
        ],
        "defaultArgs": ["false"],
        "updateReferences": true
      }
    }
  ]
}
```

### Pipe from `stdin`

```bash
cat patch.json | java -jar target/java-json-patcher-1.0-SNAPSHOT.jar -p ./my-project -f - --dry-run --diff --json
```

## Running Tests

```bash
./mvnw test
```
