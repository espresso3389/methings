# Philosophy & Name Origin

## Why `me.things`?

**`me.things`** is a coinage from the archaic English word ***methinks*** (*"it seems to me"* — personal thought and judgment), turning ***thinks*** into ***things***.

- **`methinks` -> `me.things`**: An AI agent that does not stop at *thinking* or generating text, but reaches directly into the user's real-world ***things*** — cameras, sensors, USB-C peripherals, microcontrollers, robots, local Linux tools, and personal apps.
- **Dot notation (`me.` namespace)**: Everything sits under **`me`** — the user's own personal devices, data, keys, and consent — rather than a centralized cloud service.
- **`me.me` as *meme* (propagating ideas across *me* to *me*)**: Coined from ***meme*** — a cultural gene that replicates, propagates, and adapts from one host to another — layered with *me to me*. Rather than treating devices as isolated silos, `me.me` lets skills, apps, files, memories, and session context propagate organically across the user's own devices over a private, zero-knowledge peer mesh, adapting cleanly to each device's hardware and environment.

## Design Compass (When Trade-Offs Arise)

Use these principles as a tie-breaker whenever an architectural or UX decision feels ambiguous:

1. **From Thinking to Doing (Outcome First, Low Friction)**
   Prefer delivering the actual artifact, hardware action, or state change over explaining how the user could do it manually. Remove unnecessary setup friction, modal clutter, and glue steps wherever safe.
2. **Personal Sovereignty (`me.` First)**
   The device belongs to the user. Favor self-contained, offline-capable execution, loopback defaults, end-to-end encrypted zero-knowledge transport, and explicit user-granted permissions over external dependencies or silent automation.
3. **Physical World as a First-Class Citizen**
   Treat a smartphone as an autonomous computer with eyes, ears, radios, and USB-C/BLE limbs — not merely a chat client. Hardware, spatial context, and real-world peripherals are core capabilities, not afterthoughts.
4. **Unified Experience Over Internal Plumbing**
   Users care about what a creation or session accomplishes, not whether it is an HTML app, a managed Linux-backed package, or a native Android APK. Keep internal representations clean and inspectable (open source, portable packages), while presenting a cohesive, predictable UI.
5. **Explicit Boundaries Over Fragile Magic**
   When crossing real physical or security boundaries — such as device permissions, exclusive hardware ownership, or handing off a session from one phone (`Termux` / `AVF` / attached USB devices) to another — represent the boundary explicitly rather than pretending two different environments are identical.
