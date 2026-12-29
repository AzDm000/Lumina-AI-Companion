# Lumina AI Companion

A dual-system autonomous Minecraft **1.21.4 (Fabric / Java 21)** AI companion architecture pairing a low-latency, zero-X-ray physical execution engine (**System 1: `LuminaAgent`**) with an asynchronous LLM reasoning & social service (**System 2: `LuminaBrain`**).

## Architecture

```
Lumina-AI-Companion/
├── LuminaAgent/   # System 1 — Minecraft 1.21.4 Fabric server-side mod (Java 21)
│                  #   Time-sliced 3D A* pathfinding, 0.90m compact physics,
│                  #   SubjectiveWorldView (zero X-ray), HomesteadManager,
│                  #   TechTreePlanner, TacticalCombatSystem, AutonomyEngine
└── LuminaBrain/   # System 2 — External Node.js ESM cognitive service
                   #   DeepSeek-Flash tool-calling, prompt-cache-aware token budget,
                   #   social memory, (lifeEpoch, stateSeq) fenced TCP JSON bridge
```

### Core Design Principles
- **Strict S1/S2 Separation**: System 1 handles real-time 20 TPS survival, navigation, mining, building, fishing, sleeping, and combat with zero LLM tokens; System 2 handles social conversation, strategic project selection, and long-term memory over a local TCP bridge (`127.0.0.1:25590`).
- **Zero X-Ray & Pure Vanilla Physics**: All block interactions use vanilla `useItemOn` / progressive mining and `SubjectiveWorldView` optical frontier perception; compact `0.6w × 0.9h` hitbox geometry is unified across navigation, workstations, and homestead topology.
- **Zero-Token Sleep**: When no real players are online, the agent automatically enters 0-token sleep and wakes on player join.

## Quick Start

### 1. Build & Test System 1 (`LuminaAgent`)
Requires **JDK 21**.
```powershell
cd LuminaAgent
.\gradlew.bat build --no-daemon
```
Output jar: `LuminaAgent/build/libs/lumina-agent-<version>.jar` (server-side Fabric mod for Minecraft 1.21.4, Fabric Loader `>=0.16.14`).

### 2. Configure & Run System 2 (`LuminaBrain`)
Requires **Node.js 20+**.
```bash
cd LuminaBrain
cp .env.example .env
# Edit .env and set DEEPSEEK_API_KEY and BRIDGE_TOKEN
npm run test:smoke
npm start
```

## License
All rights reserved unless otherwise specified.
