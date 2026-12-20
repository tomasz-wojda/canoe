# Canoe

Canoe is a local chat workbench for LM Studio and compatible providers. It keeps conversations in SQLite, streams responses in the browser, and supports project prompts, profiles, search, archive, export and live telemetry.

## Start from a checkout

Use a JDK 21 or newer. The first build needs access to Gradle and Maven Central.

**Windows CMD**

```cmd
gradlew.bat check jar
bin\canoe.bat start --no-open
```

**Linux or macOS**

```sh
./gradlew check jar
./bin/canoe start --no-open
```

Open [Canoe](http://127.0.0.1:8787). The server stays in the foreground. In a second terminal in the same directory, run the launcher with `status` or `stop`. Rebuild with `check jar` after changing source. The checkout launcher uses the last built JAR and classpath.

## Start a conversation

1. Open **Models & Providers**. Load a local LM Studio model or add a provider and select its models.
2. Open **Chat**, choose **New Quick Chat**, and select an available model. Canoe blocks missing or unavailable selections.
3. Press Enter or Ctrl+Enter to send, Shift+Enter for a newline, and Escape to stop. Use **Archived chats** to restore a conversation.

## Operating limits

Use Canoe on a trusted single-user machine. It binds to loopback. Profiles share provider settings and are selectable workspaces without passwords. A remote model receives conversation history, the current prompt and applicable instructions. Verify the destination before sending sensitive content.

The default data directory is `.canoe/` under the working directory. Before upgrading, stop Canoe and back up that directory, including the private credential vault. The first launch upgrades SQLite schema v1 to v2. Older builds cannot open v2 databases.

See the [quickstart](docs/quickstart.md) for deployment, remote providers and rollback, [verification report](docs/verification.md) for tests and release checks, and [gap report](docs/gaps.md) for G01–G10.
