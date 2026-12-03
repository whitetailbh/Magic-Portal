# MTG Portal

A personal Magic: The Gathering practice portal. You play any deck against an AI opponent at the difficulty you
choose, then get coaching on your play. The rules engine is [Forge](https://github.com/Card-Forge/forge): about
34,000 scripted cards, with the stack, priority, triggers, replacement effects, layers and combat all handled. This
project adds a web front end, deck management, game recording and an AI coach on top of Forge.

## What works today

| Feature | Status |
|---|---|
| Play against the AI in the browser (priority, targeting, mana payment, combat, choices, scry-style piles, damage assignment) | ✅ |
| Import decks from Arena/MTGO/plain text lists | ✅ |
| Import decks from a Moxfield, Archidekt or MTGGoldfish link (Forge's importers; needs internet) | ✅ (untested in the build sandbox, which had no access to those sites) |
| Format legality: Standard, Pioneer, Modern, Legacy, Vintage, Pauper, Premodern, Commander | ✅ |
| AI difficulty: Easy / Medium / Hard / Expert | ✅ (Forge AI profiles; Hard and Expert add Monte Carlo lookahead) |
| Opponent deck: one of your decks, or a deck Forge builds for the format from its archetype data | ✅ |
| Game records: rules log, a board snapshot every turn, every decision you made | ✅ |
| Post-game coach (Claude reviews your last game) | ✅ needs Anthropic credentials (see below) |
| Opponent fetches a current meta deck online | ⏳ next step |
| Opponent learns how decks play over many games (deck playbooks) | ⏳ next step |
| Best-of-three with sideboarding | ⏳ planned |

## Setup (your computer)

You need git, a Java 21+ JDK and Maven 3.9+.

```bash
./setup.sh      # one time: clones and builds Forge next to this folder (~850 MB), then builds the portal
./run.sh        # starts the server
```

Then open http://localhost:7070.

**Coach credentials:** run `ant auth login` (Anthropic's CLI, browser sign-in), or set `ANTHROPIC_API_KEY` before
`./run.sh`. The coach uses the `claude-opus-5-5` model at high effort. Each review is saved, so you only pay once per
game unless you click "Regenerate".

> If Claude Code warns that its own `/login` is expiring or has ended, run `/login` before going on. Otherwise
> Claude Code can switch to the `ant` sign-in without asking, which sends the conversation so far to that Console
> organization and bills it.

**Card images:** your browser loads them from Scryfall. Untick "Card images" to use text-only cards.

## How to play

- **Decks tab:** paste a list or a deck link, then import. Legality for each format is shown as coloured pills.
- **Play tab:** choose a format, your deck, the opponent's deck and a difficulty.
  - Click cards to play them. Green cards are playable right now.
  - The gold button passes priority or confirms (Space/Enter). The other button cancels (Esc).
  - To target a player, click their life total.
  - "Phase stops" sets where the game pauses to give you priority. It always stops when something is on the stack.
- **History & Coach tab:** shows every finished game. Click "Coach me on this game" for a review.

## Layout

```
mtg-portal/
  server/      Java 21 server (Javalin + Forge)
    PortalGuiBase.java    headless stand-in for Forge's desktop GUI layer
    WebGuiGame.java       Forge's "screen" for one player: forwards board state to the browser and
                          blocks the game thread on the browser's answers
    StateSerializer.java  GameView -> JSON, hiding cards you are not allowed to see
    GameSession.java      match setup, AI difficulty, browser actions, game recording
    Decks.java            .dck storage, list parsing, URL import, legality
    Coach.java            post-game review with Claude
    PortalServer.java     HTTP + WebSocket API
  web/         single-page UI (no build step)
  data/        your decks (Forge .dck) and game records (JSON + coach reviews)
```

Licensing: Forge is GPL-3.0. That's fine for a personal project, but anything distributed that includes Forge
code has to be GPL as well.
