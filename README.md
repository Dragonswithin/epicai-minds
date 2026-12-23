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

## AI tools

While the server runs, an AI assistant on the same computer can ask the plugin
what the model costs, what a resident remembers and why a player gets no reply.
If you allow it, the assistant can also read what players said to residents and
give a village a name.

**The tools are off until you switch them on.** Set `ai-tools.access` in
`plugins/EpicAI-Minds/config.yml` and restart the server:

| `ai-tools.access` | What an assistant may do |
| --- | --- |
| `"off"` | Nothing. This is the default, also when the word is missing or unknown. |
| `"read"` | Use the reads below. What players said to residents is withheld. |
| `"full"` | Use the reads, **read what players said to residents**, and use `name_village`. |

A `config.yml` from an earlier version lacks this setting, and updating the
plugin does not add it. Put these lines at the end of the file:

```yaml
ai-tools:
  access: "read"
```

**Before you choose `full`:** residents remember what players told them, even in
confidence, and with `full` an assistant can read it. An assistant whose model
runs on somebody else's computers, as Claude's does, sends those words to the
company that runs it. That is so even if your residents use a local model.

**What an assistant learns about your players.** With `read` and with `full`,
answers hold player names and IDs. They say what each player's conversations
cost, whether a player is online and alive, how far they are from a resident,
which players a resident remembers and what those players did to it or with it.
A village's ID is the position of one of its beds. No answer holds an API key, a
database address or password, or a prompt. Nobody in the game is told that an
assistant asked, so switch the tools on only if that is all right for you and
your players.

### Reads

| Read | What it answers |
| --- | --- |
| `status` | The plugin version, how many residents are recorded and whether they may talk, the provider and model with its latest failure, the request queue and the memory database. |
| `spend` | What the model cost today and this month against the budget limits: for the server, for one player and for those who spent most. `/minds usage` prints the same report. |
| `residents` | Every recorded resident with its profession, the IDs that the next two reads take, and its village's ID and name. |
| `resident_memory` | What one resident remembers: how many entries of each kind, how old they are, which subjects and whom they concern, and the entries in pages. With `full`, also the text of what was said in conversations. |
| `explain_reply` | Why a player gets no reply from a resident: each rule, the value it saw and what would satisfy it, and how the player's latest tries ended. |

No read changes anything, starts a conversation or sends a request to the
residents' model, so none adds to its costs. What `status` and `explain_reply`
say about the provider and the database is what the plugin saw when it last
needed them.

### Changes

| Change | What it does | How to undo it |
| --- | --- | --- |
| `name_village` | Gives a village a name, or another one, by the rules of `/minds village name`. Its residents use the name from their next answer on. | The same with the old name. **An assistant cannot make a village nameless again.** An operator who stands in it can, with `/minds village rename`; a model may then write another name, which costs one request. |

Calling `name_village` changes nothing yet. The assistant gets a plan that says
what will be different and how to undo it, and applying the plan is a second
step. It is refused if the village's name has changed since. The plugin cannot
see whether you agreed, so have your assistant's program ask you before each
`plugin_apply`. The server log keeps each new name with the one before it.

No tool speaks as a resident or a player, and none changes a provider, a key or
a spending limit. `/reply` and `/minds village rename` stay commands: the first
speaks for a player, and the second has a model write a new name. The tools
describe these commands but cannot run them.

### Connect an assistant

The plugin's jar is also the program that an assistant starts to reach the
running plugin: an MCP
([Model Context Protocol](https://modelcontextprotocol.io)) server on standard
input and output. It opens no port. With Claude Code, for example:

```bash
claude mcp add epicai-minds -- java -jar /path/to/server/plugins/epicai-minds-0.2.0-SNAPSHOT.jar mcp
```

Other assistants take the same command in their MCP settings. It needs Linux or
macOS, the Java version that runs the server, and the system account that runs
the server. The assistant gets three tools: `plugin_tools` lists the operations,
`plugin_call` reads or plans a change, and `plugin_apply` makes a planned
change. So you can allow the first two for good and be asked each time for the
third. To test the connection, run the `java` command with `check` in place of
`mcp`.

With `full`, `plugin_call` is also what reads players' words. Do not allow it
for good if you want to be asked before each such read.

The file name holds the version, so the command changes with an update unless
you rename the file. The running plugin decides what is allowed, and no tool can
change `ai-tools.access`. The program reaches it through `ai-tools.sock`, a
private file in the plugin's folder that is there while the server runs with the
tools on.

## License

[GNU General Public License version 3 only](LICENSE) (`GPL-3.0-only`).
