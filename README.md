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
| Opponent deck: one of your decks, a deck Forge builds for the format, or a **recent tournament deck** | ✅ |
| Tournament decks: top finishers of the latest MTGO Challenges/events (Standard, Pioneer, Modern, Pauper, Legacy, Vintage) from Forge's deck archive, re-checked daily; browse, save, or let the AI pick a random top-8 list | ✅ |
| Card images: downloaded once from Scryfall by the server and cached in `data/images` | ✅ |
| AI learns each deck: detects the archetype, starts from matching AI settings, then experiments and keeps what wins; learns key cards and the opposing cards that hurt it; writes a playbook. Free and built in (optional Claude engine) | ✅ |
| Game records: rules log, a board snapshot every turn, every decision you made | ✅ |
| Post-game coach: free built-in review (land drops, mana use, missed attacks, screw/flood, damage sources, deck notes, card performance); optional deeper Claude review | ✅ |
| **Commander** games: 40 life, command zone with commander tax, commander damage (21 to lose), 100-card singleton decks; opponents can be any of Forge's ~180 official Commander precons, a Forge-generated Commander deck, or one of your decks | ✅ |
| **Multiplayer Commander** (3 or 4 players): you against 2 or 3 AI opponents, each with its own deck (mix precons, generated decks and your own). Free-for-all: tap an opponent's life total to choose whom your attackers go after. If you're knocked out, the game ends as a loss; your record shows it as "Commander (4-player)" | ✅ |
| Win/loss record per deck: on every deck row, plus a breakdown by difficulty, opponent deck and format, and your last games | ✅ |
| Play from an iPhone/iPad/Android phone: touch layout, long-press to read a card, Home Screen icon, optional password | ✅ |
| Best-of-three with sideboarding | ⏳ planned |

## Setup (your computer)

> **On Windows?** Use the Windows installer instead. It sets everything up as an always-on home server.
> See **[WINDOWS.md](WINDOWS.md)**. The steps below are for Linux and macOS.

You need git, a Java 21+ JDK and Maven 3.9+.

```bash
./setup.sh      # one time: clones and builds Forge next to this folder (~850 MB), then builds the portal
./run.sh        # starts the server
```

Then open http://localhost:7070.

**Coach and learning engine:** both run **free and built in** by default; no API key needed. The setup screen's
"Coach & learning engine" lets you switch to **Claude** for deeper, written-out reviews and playbooks; with a key set,
each game review also offers a one-off "Deeper review with Claude" button.

**Claude credentials (optional):** run `ant auth login` (Anthropic's CLI, browser sign-in), or set `ANTHROPIC_API_KEY` before
`./run.sh`. The coach uses the `claude-opus-5-5` model at high effort. Each review is saved, so you only pay once per
game unless you click "Regenerate".

> If Claude Code warns that its own `/login` is expiring or has ended, run `/login` before going on. Otherwise
> Claude Code can switch to the `ant` sign-in without asking, which sends the conversation so far to that Console
> organization and bills it.

**Card images:** the server fetches each image from Scryfall the first time it is needed (politely, one request at a
time) and serves it from `data/images` after that. Images for a deck are pre-fetched when you import or play it.
Untick "Card images" for text-only cards.

## How the AI learns

For every deck the AI pilots, `data/learning/<deck>/` holds its results, a playbook and a tuning history. After each
game (if "AI learns from each game" is ticked) it updates them. Changes apply from the next game, on top of the
difficulty's stock profile (not on Easy).

**Built-in engine (default, free).**
1. Reads the deck list and works out its **archetype** (aggro, burn, control, ramp or midrange) from the cards' types,
   mana values and rules text.
2. Starts the AI on **preset Forge AI settings** for that archetype. Examples: aggro attacks into trades and chains
   burn; control counters spells of mana value 2 and up, holds flash creatures and plays defensively.
3. **Experiments.** Once a settings version has 4 games, it takes the best version so far, nudges one or two settings
   and tries that. A version that does 15+ points worse than an earlier one is rolled back.
4. Learns from the game logs which of its own cards it wins with, and which **opposing cards hurt it most**. Decks with
   counterspells are told to always counter those.
5. Writes a **playbook**: game plan, mulligans, key cards, matchup record.

**Claude engine (optional, needs an API key).** Claude reads the full game record, writes a prose playbook and picks
the settings itself. Each study is one Claude request (medium effort).

Each tuning is a numbered version with its own win/loss record, shown under "AI knowledge" with the reason for the
change. "Study this deck" sets a deck up before its first game.

Forge may warn "AI can't play these cards well" when a deck has cards its AI has no logic for; the game still runs.

## How to play

- **Decks tab:** paste a list or a deck link, then import. For Commander decks, put the commander under a `Commander` heading (Moxfield and Archidekt exports already do this). Legality for each format is shown as coloured pills.
- **Play tab, Commander:** choose **Players: 2, 3 or 4**. Each extra opponent gets its own deck picker. During a multiplayer game, attacking creatures show which player they're attacking, and players who are out are greyed out.
  Each deck shows your win-loss record. Open a deck for a breakdown by difficulty, opponent deck and format.
- **Play tab:** choose a format, your deck, the opponent's deck and a difficulty.
  - Click cards to play them. Green cards are playable right now.
  - The gold button passes priority or confirms (Space/Enter). The other button cancels (Esc).
  - To target a player, click their life total.
  - "Phase stops" sets where the game pauses to give you priority. It always stops when something is on the stack.
- **History & Coach tab:** shows every finished game. Click "Coach me on this game" for a review.

## Running it in the cloud

To play without your home computer, run the portal on a small cloud server, about €4–5 a month at Hetzner or free on Oracle Cloud.
`deploy/install.sh` sets up everything on a fresh Ubuntu server: Java, the Forge build, a service that starts on boot, a password, and HTTPS.
**See [DEPLOY.md](DEPLOY.md) for step-by-step instructions.**
To use a spare Windows PC at home instead, see [WINDOWS.md](WINDOWS.md).

## Playing on your iPhone

The server runs on your computer and the phone uses Safari, so there's nothing to install from the App Store. Your computer has to be on (and awake) while you play.

1. **Set a password first.** Start the server with one so nobody else on the network can get in:
   ```bash
   PORTAL_PASSWORD='pick-something' ./run.sh
   ```
   On Windows, the [Windows installer](WINDOWS.md) asks for the password instead.
2. **Find the address.** On startup the server prints lines like
   `on your phone (same Wi-Fi / Tailscale): http://192.168.1.23:7070`.
3. **Open it on the phone** (same Wi-Fi as the computer) in Safari and log in. You stay logged in for a year.
4. **Add it to your Home Screen:** Share button → *Add to Home Screen*. It opens full-screen like an app, with its own icon.
   A Home Screen app keeps its own cookies, so you log in once more the first time you open it from there.

**Away from home:** install [Tailscale](https://tailscale.com) (free for personal use) on the computer and the iPhone and sign in to both with the same account.
Then use the `100.x.y.z` address the server prints, from anywhere. That's the simplest safe option.
Cloudflare Tunnel also works if you want a public web address, but only do that with `PORTAL_PASSWORD` set.
Don't port-forward 7070 on your router.

**If it won't load:** your computer's firewall may be blocking port 7070. On macOS, allow incoming connections for Java when asked. On Windows, the installer adds the firewall rule. Also make sure your home network is set to *Private*.

**Playing on the phone:**
- Tap a card to play or select it, the same as clicking.
- **Touch and hold** any card to see it full size; tap anywhere to close.
- The prompt and the OK / Cancel buttons are pinned to the bottom of the screen. Your hand scrolls sideways.
- If iOS reloads the page after you switch apps, it drops straight back into the running game. Nothing is lost, because the game lives on the server.
- Turn off "Card images" (top right) to save mobile data when you're not on Wi-Fi.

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
    Coach.java            post-game review with Claude (optional)
    LocalCoach.java       built-in post-game review (free)
    LocalLearner.java     built-in deck learning: archetype, presets, experiments, playbook
    CardInfo.java         card roles (land, creature, removal, counter, burn, ramp...) from Forge's card data
    Learning.java         per-deck playbooks and AI profile tuning
    MetaDecks.java        recent tournament decks from Forge's archive
    ImageCache.java       Scryfall image download + cache
    PortalServer.java     HTTP + WebSocket API
  web/         single-page UI (no build step)
  data/        your decks, game records, coach reviews, image cache, tournament decks, AI learning
```

Licensing: Forge is GPL-3.0. That's fine for a personal project, but anything distributed that includes Forge
code has to be GPL as well.
