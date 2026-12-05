# ADR-008: Settings in DataStore (Preferences), Diagnostics event schema
Status: accepted
- Settings: Jetpack DataStore Preferences. Contacts are never copied; only alias -> contact lookup key.
- Diagnostics event = {timestamp, subsystem, type, outcome, latencyMs?}. Enumerated types and outcomes only; free-text fields are forbidden by the type system (sealed classes), which enforces "no names, numbers, notification text, audio".
- Ring buffer in memory (500 events); small rotating file (max 300 events) written on state changes and on fault, for post-mortem after a kill.
