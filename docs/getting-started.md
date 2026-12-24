# Getting Started with dede-java

This guide will walk you through setting up `dede-java` for high-performance dependency exploration.

## 🛠️ Prerequisites
- **Java 21** (Required for Virtual Thread and Record support)
- **Maven 3.9+**

## 📦 Installation & Build

1. Clone the repository.
2. Build the executable JAR:
```bash
mvn clean package
```

## 🔍 Scanning Your Codebase

### Standard Local Scan
To scan a standard Maven project or a directory of Java files:
```bash
java -jar target/dede-java-0.0.1-SNAPSHOT-exec.jar /path/to/project
```

### OSGi / Hybrid Scan
If you have a project with 1000+ bundles (e.g., an AEM environment), ensure the platform JARs are in a directory within your scan path. `dede-java` will:
1. Parse your local source code.
2. Index the external JARs using the **Metadata Cache**.
3. Link them via `WIRES_TO` relationships.

### The Metadata Cache
On the first run, a `.dede-cache.json` file is created. This file stores the OSGi metadata of all scanned JARs. Subsequent runs will skip parsing these JARs unless they have changed (validated by file size and timestamp), resulting in near-instant scans for massive platforms.

## 🤖 Serving the Graph to AI Agents (MCP)

`dede-java` can serve a finished scan over stdio as a Model Context Protocol server:

```bash
java -jar target/dede-java-0.0.1-SNAPSHOT-exec.jar /path/to/project --mcp
```

See the MCP section of the [README](../README.md) for the available tools and Claude Code setup. Run `--help` for the full list of CLI options.

## 📂 Project Structure
- `src/main/java/com/dede/discovery`: Project scanners and specialized parsers (Java, Manifest, DS, HTL, content).
- `src/main/java/com/dede/domain`: Graph engine, models, and metadata cache.
- `src/main/java/com/dede/cli`: Command-line entry point and options.
- `src/main/java/com/dede/mcp`: MCP server.
- `docs/adr`: Architectural Decision Records.
- `bmad/gastown/bead/.issues`: Implementation task logs (Beads).
