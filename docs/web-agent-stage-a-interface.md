# Stage A interface freeze (332, Funk approved Claude plan)
Baseline main cf9037f3. GPT initial review, Claude final review. No merge/package without Funk approval.

## extract(page) frozen return
{stop, candidates[], users, rows, level, anchors, path, href}
level enum: rows|replies|turn|main|sr|none. anchors: {turns,dataTurn,mainMd,srOnly,srAsst,srUser,segLens[]} counts only, no body text.
Rules: every level needs positive assistant role evidence; user evidence excludes; zero candidates => level none, never guess main paragraphs/user text/footer.

## Probe schema (Stage B, per provider Claude/Gemini/Doubao)
Record provider, device, app version, extractDiag poll/rows/candidates/level/anchors, claim state, reply code. Fixtures derive only from desensitized real DOM (tags/class/data-*/role/aria, text lengths), guessed fixtures labelled and not acceptance.

## ContextPolicy frozen state machine (all agent types)
Modes: independent (new topic/new task), continue (same topic, bound conversation id), summary-renew (over adaptive limit).
Adaptive limit per provider capability; unknown => conservative default, down-tune on truncation/error. Trigger 70-80%, summary keeps goal/decisions/open items/constraints, split confirmed vs unconfirmed, first turn of new conversation restates goal, mismatch aborts. Old conversation id kept for traceability.

## Acceptance
Per provider: probe anchors, role evidence per level, negative fixtures (user, You said, thinking/tool, history, empty, footer), zero-candidate none, real-device channel reply code + claim completed + level log, GPT initial + Claude final.
