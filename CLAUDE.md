# CLAUDE.md

## Workflow

काम पूरा होने पर खुद:

1. नई branch बनाओ, commit और push करो
2. `gh` से PR बनाओ
3. tests/checks pass हों तो PR merge करो और branch delete करो
4. `main` पर वापस आकर pull करो

Checks fail हों तो merge मत करो, पहले ठीक करो।
force push कभी मत करो।
`.env`, passwords या keys कभी commit मत करो।
