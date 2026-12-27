# Decisions for the owner

Only the owner writes in an **Answer** field.

## HB-1 (2026-12-25): Should teammates be able to send each other free text?

- **Evidence:** in a live 8v8 game a `note` never reaches a teammate, and there is no other way to talk. Since cycle 3 teammates see
  each other's planned orders, which covers "I attack this city" but not "wait two rounds".
- **Options**
  1. Free-text team chat. Most useful, but both app stores require reporting, blocking and moderation for user-written content.
  2. Fixed phrases and map pings ("attack here", "need help here"). No moderation duty, translatable, quick on a phone.
  3. Nothing in the app; players use their own chat.
- **Recommendation:** 2.
- **Unlocks:** team communication in the phone client.
- **Answer:**

## HB-2 (2026-12-25): Keep adding orders by hand, or replay the client's View calls?

- **Evidence:** players can now research, build, buy, adopt policies, move, attack, found, upgrade and hold. They still cannot choose
  promotions, order worker improvements, pillage, or annex or raze a city; the AI does some of it. `CLAUDE.md` step 3 plans to send
  each `View.try...` call as an intent (about 60 functions).
- **Options**
  1. Go on by hand, one order type at a time. Small and safe, but each one is written twice (server and client).
  2. Build the generic replay of View calls now. Covers everything the phone app can do, but many `try...` functions do not check
     their conditions yet, so each needs a guard before untrusted players may call it.
- **Recommendation:** 2, starting with promotions and worker improvements, and keep today's orders for bots.
- **Unlocks:** the remaining player actions, and the phone client's protocol.
- **Answer:**
