# EpicAI Minds

EpicAI Minds gives village residents persistent memories and optional dialogue
on Paper 26.3. PostgreSQL stores memories by character identity. EpicAI Villagers
supplies identity and behavior, and EpicAI Core controls physical actions.
With NavidromeCraft installed, residents can also recognize nearby music.

## Build and test

Use JDK 25, Bash and `flock`. Clone the four repositories side by side.
All three API jars are required to compile, even for optional integrations.

```bash
git clone https://github.com/Dragonswithin/epicai_core.git
git clone https://github.com/Dragonswithin/epicai-villagers.git
git clone https://github.com/Dragonswithin/NavidromeCraft.git navidromecraft
git clone https://github.com/Dragonswithin/epicai-minds.git
(cd epicai_core && ./gradlew jar apiJar)
(cd epicai-villagers && scripts/run_gradle_serial.sh assemble)
(cd navidromecraft && ./gradlew :plugin:apiJar)
cd epicai-minds
scripts/run_gradle_serial.sh build
```

The script reads Core's `paperApiVersion`. Set `EPICAI_CORE_ROOT` to use another
Core checkout. To select specific artifacts, supply `EPIC_AI_CORE_API_JAR`,
`EPIC_AI_VILLAGERS_API_JAR` or `NAVIDROMECRAFT_API_JAR`. The music API must use
`io.github.dragonswithin.navidromecraft.api`. Tests run without a live model,
Minecraft server or PostgreSQL instance.

## Configure and run

1. Install the Core runtime and `build/libs/epicai-minds-0.2.0-SNAPSHOT.jar`
   in `plugins/`. Install the Villagers runtime (API 6.x) for resident dialogue.
   Keep compile-only API jars out of `plugins/`.
2. Create a dedicated PostgreSQL database and a role that can create tables.
   Copy [config.yml](src/main/resources/config.yml) to
   `plugins/EpicAI-Minds/config.yml` and set `database.jdbc-url`,
   `database.username` and `database.password`. With no database configured,
   Minds cannot start. It applies the [schema](src/main/resources/memory)
   on startup. A main-world replacement reported by Core clears world-bound
   memories, character sheets and event cursors.
3. Inference and dialogue default to disabled. To enable conversations, set
   `inference.mode` to `local-chat` or `claude`, configure that provider,
   set `dialogue.enabled: true` and restart. The local provider requires a
   loopback endpoint, model alias and API key. Claude sends player messages
   and resident context to Anthropic and uses paid API credits. Check the
   configured model ID, prices and budget limits before enabling it.
4. Grant `epicai.minds.talk` to participants. Use `/reply <resident name>`
   to start a conversation and `/minds usage` to inspect usage as an operator.
   See [commands and permissions](src/main/resources/plugin.yml).

## License

[GNU General Public License version 3 only](LICENSE) (`GPL-3.0-only`).
