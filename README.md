# Glass Trader (Fabric 1.21.11, client-side)

Walks a loop: takes emeralds from an input chest, trades with glass villagers, puts the glass in an output chest, repeats.

## Getting the jar from GitHub
1. Create a new GitHub repo and upload everything in this folder (keep the folder structure, including `.github/`).
2. Open the **Actions** tab. The "Build mod" workflow runs on every push (or press "Run workflow").
3. When it's green, open the run, scroll to **Artifacts** and download `glass-trader-jar`.
4. Unzip it and put `glass-trader-1.0.0.jar` in your `mods` folder (needs Fabric Loader + Fabric API for 1.21.11).

If the build fails, open the failed step and send me the red error lines.

## Commands
- `/glasstrader add walk|sweep|input|trade|output`  record a stop where you're standing
- `/glasstrader list | undo | clear`
- `/glasstrader emeralds <n>`  emeralds topped up to per input visit
- `/glasstrader start | stop | status`
- `/glasstrader sprint <true|false>`, `delay <ticks>`, `item <id>`

Stop types:
- **input / output**: look at the chest while running the command.
- **sweep**: a waypoint that trades with every villager that comes within reach while walking toward it.
- **trade**: stand still and trade with every villager in reach.
- **walk**: plain waypoint for corners.
