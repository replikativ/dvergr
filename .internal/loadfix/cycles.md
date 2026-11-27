# Remaining namespace cycles

The source and target are the runtime load edge. The return path follows static requires in the current source graph.
The audit records a runtime operation once per target. A loop over three fixed libraries therefore contributes three edges.

The original joint conflict was the daemon loading the web server while the JSON API loaded the daemon. The daemon and CLI keep the web server optional because it needs Reitit and Nextjournal Markdown. That leaves room for the API’s static daemon dependency.

The expanded scan found two more joint choices. Review now requires workflow, preserving the original audit’s direction, and workflow resolves review callbacks at runtime. Actor transport can require Telegram and the room APIs directly. Skill dispatch retains the lazy edge back into actor transport.

## Checkpoint and room lifecycle

Extract the checkpoint storage and live-Run index into lower namespaces that both recovery and Run creation can require. Move room world/write checks and grant state into a room lifecycle namespace shared by room construction and fork settlement. Pass participant construction and message refresh into discourse as callbacks, and have the caller pass the work-submission function into the sandbox work adapter.

| Source | Runtime target | Sites | Static return path |
| --- | --- | ---: | --- |
| `dvergr.agent.checkpoint` | `dvergr.agent.run` | 1 | dvergr.agent.run → dvergr.chat.context → dvergr.sandbox → dvergr.system.rooms → dvergr.agent.checkpoint |
| `dvergr.agent.checkpoint` | `dvergr.system.rooms` | 3 | dvergr.system.rooms → dvergr.agent.checkpoint |
| `dvergr.discourse` | `dvergr.agent.room-context` | 6 | dvergr.agent.room-context → dvergr.discourse |
| `dvergr.discourse` | `dvergr.rooms.messages` | 2 | dvergr.rooms.messages → dvergr.discourse |
| `dvergr.sandbox.work` | `dvergr.discourse` | 1 | dvergr.discourse → dvergr.sandbox.work |
| `dvergr.system.forks` | `dvergr.system.rooms` | 3 | dvergr.system.rooms → dvergr.system.forks |
| `dvergr.system.rooms` | `dvergr.discourse` | 2 | dvergr.discourse → dvergr.system.rooms |
| `dvergr.system.rooms` | `dvergr.rooms.forks` | 1 | dvergr.rooms.forks → dvergr.system.rooms |

## Daemon and host operations

Pass host operations, an MCP listener factory and daemon lifecycle functions to runners and transport handlers at construction. Separate the operation implementation and dispatch table from the API entry points that use it. Move review decision persistence and IDs into a lower namespace shared by workflow and review. Inject skill dispatch into the skills service so it has no dependency on Telegram or actor transport.

| Source | Runtime target | Sites | Static return path |
| --- | --- | ---: | --- |
| `dvergr.agent.experiment.runner` | `dvergr.mcp.server` | 2 | dvergr.mcp.server → dvergr.ops → dvergr.agent.experiment.runner |
| `dvergr.agent.experiment.runner` | `dvergr.ops` | 2 | dvergr.ops → dvergr.agent.experiment.runner |
| `dvergr.agent.experiment.runner` | `dvergr.orchestration.daemon` | 4 | dvergr.orchestration.daemon → dvergr.agent.experiment.runner |
| `dvergr.agent.review` | `dvergr.ops` | 2 | dvergr.ops → dvergr.agent.review |
| `dvergr.agent.workflow` | `dvergr.agent.review` | 1 | dvergr.agent.review → dvergr.agent.workflow |
| `dvergr.agent.workflow` | `dvergr.ops` | 3 | dvergr.ops → dvergr.agent.workflow |
| `dvergr.channels.telegram-commands` | `dvergr.orchestration.daemon` | 1 | dvergr.orchestration.daemon → dvergr.channels.telegram → dvergr.channels.telegram-commands |
| `dvergr.discourse.commands` | `dvergr.orchestration.daemon` | 3 | dvergr.orchestration.daemon → dvergr.discourse.commands |
| `dvergr.mcp.server` | `dvergr.orchestration.daemon` | 1 | dvergr.orchestration.daemon → dvergr.mcp.server |
| `dvergr.model.api.claude-code` | `dvergr.mcp.server` | 1 | dvergr.mcp.server → dvergr.ops → dvergr.agent.experiment.runner → dvergr.model.api.claude-code |
| `dvergr.ops` | `dvergr.orchestration.daemon` | 6 | dvergr.orchestration.daemon → dvergr.channels.telegram → dvergr.ops |
| `dvergr.orchestration.skills` | `dvergr.actors.transport` | 1 | dvergr.actors.transport → dvergr.channels.telegram → dvergr.discourse.commands → dvergr.orchestration.skills |

## Catalog runners

Move room benchmark plans and fixtures below both the runner and the public façade. Move shared wiki schema and catalog helpers into a lower namespace used by both the version dispatcher and v4.

| Source | Runtime target | Sites | Static return path |
| --- | --- | ---: | --- |
| `dvergr.catalog.room` | `dvergr.catalog.room-run` | 1 | dvergr.catalog.room-run → dvergr.catalog.room |
| `dvergr.catalog.wiki` | `dvergr.catalog.wiki-v4` | 1 | dvergr.catalog.wiki-v4 → dvergr.catalog.wiki |

## Registries and persistence

Put the tool registry and registration API in a lower namespace, and assemble the built-in registrations in one host layer. Pass Run and daemon operations into tools that need them. Move portable resource algebra and experiment scorecard validation into leaf namespaces required by both the domain façade and storage backends.

| Source | Runtime target | Sites | Static return path |
| --- | --- | ---: | --- |
| `dvergr.chat.schema` | `dvergr.tools` | 1 | dvergr.tools → dvergr.chat.context → dvergr.chat.schema |
| `dvergr.resource` | `dvergr.resource.datahike` | 1 | dvergr.resource.datahike → dvergr.resource |
| `dvergr.room.store.datahike` | `dvergr.agent.experiment` | 2 | dvergr.agent.experiment → dvergr.discourse → dvergr.room.store.datahike |
| `dvergr.tools` | `dvergr.agent.program` | 2 | dvergr.agent.program → dvergr.tools |
| `dvergr.tools` | `dvergr.orchestration.daemon` | 1 | dvergr.orchestration.daemon → dvergr.tools |
| `dvergr.tools` | `dvergr.tools.await-child` | 1 | dvergr.tools.await-child → dvergr.tools |
| `dvergr.tools` | `dvergr.tools.llm-call` | 1 | dvergr.tools.llm-call → dvergr.tools |

## SCI capabilities

Have the chat/agent construction layer pass capability maps to the SCI injectors. The maps can carry Run authority, observation and experiment operations, selected-world and budget access, and room lifecycle operations. Share the model-call accounting and shell/process primitives below the tools and SCI adapters; attach the per-world functions when constructing each interpreter.

| Source | Runtime target | Sites | Static return path |
| --- | --- | ---: | --- |
| `dvergr.sandbox.ns.agent` | `dvergr.agent.authority` | 1 | dvergr.agent.authority → dvergr.agent.run → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.agent |
| `dvergr.sandbox.ns.agent` | `dvergr.agent.budget` | 2 | dvergr.agent.budget → dvergr.agent.run → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.agent |
| `dvergr.sandbox.ns.agent` | `dvergr.agent.evaluators` | 1 | dvergr.agent.evaluators → dvergr.agent.evaluation → dvergr.agent.program → dvergr.agent.prompt → dvergr.sandbox → dvergr.sandbox.ns.agent |
| `dvergr.sandbox.ns.agent` | `dvergr.agent.experiment` | 4 | dvergr.agent.experiment → dvergr.agent.program → dvergr.agent.prompt → dvergr.sandbox → dvergr.sandbox.ns.agent |
| `dvergr.sandbox.ns.agent` | `dvergr.agent.observation` | 3 | dvergr.agent.observation → dvergr.agent.run → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.agent |
| `dvergr.sandbox.ns.agent` | `dvergr.agent.output` | 1 | dvergr.agent.output → dvergr.agent.run → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.agent |
| `dvergr.sandbox.ns.agent` | `dvergr.agent.program` | 6 | dvergr.agent.program → dvergr.agent.prompt → dvergr.sandbox → dvergr.sandbox.ns.agent |
| `dvergr.sandbox.ns.agent` | `dvergr.agent.subexperiment` | 1 | dvergr.agent.subexperiment → dvergr.agent.program → dvergr.agent.prompt → dvergr.sandbox → dvergr.sandbox.ns.agent |
| `dvergr.sandbox.ns.agent` | `dvergr.discourse` | 2 | dvergr.discourse → dvergr.agent.run → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.agent |
| `dvergr.sandbox.ns.io` | `dvergr.agent.process` | 4 | dvergr.agent.process → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.io |
| `dvergr.sandbox.ns.io` | `dvergr.chat.context` | 1 | dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.io |
| `dvergr.sandbox.ns.io` | `dvergr.intake.bash` | 5 | dvergr.intake.bash → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.io |
| `dvergr.sandbox.ns.io` | `dvergr.tools.llm-call` | 1 | dvergr.tools.llm-call → dvergr.tools → dvergr.sandbox.ns.io |
| `dvergr.sandbox.ns.kb` | `dvergr.chat.context` | 1 | dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.kb |
| `dvergr.sandbox.ns.kb` | `dvergr.discourse` | 8 | dvergr.discourse → dvergr.agent.run → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.kb |
| `dvergr.sandbox.ns.kb` | `dvergr.rooms.forks` | 3 | dvergr.rooms.forks → dvergr.agent.run → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.kb |
| `dvergr.sandbox.ns.kb` | `dvergr.rooms` | 6 | dvergr.rooms → dvergr.agent.run → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.kb |
| `dvergr.sandbox.ns.kb` | `dvergr.tools.llm-call` | 2 | dvergr.tools.llm-call → dvergr.chat.context → dvergr.sandbox → dvergr.sandbox.ns.kb |

## Optional and configured loads

The audit lists the optional edges and their classpath requirements. Configured authorizer and extension symbols and SCI’s approved host namespaces are runtime inputs. The built-in Foerster extension uses static functions. The principal’s current-daemon probe and the Spindel compatibility probe read already loaded namespaces and perform no load.
