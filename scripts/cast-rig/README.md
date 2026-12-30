Runs the real casting code on a computer, against a simulated phone and TV.

`run.sh <folder of the cast sources> <name> [scenario]` builds and runs `Scen.kt` (55 checks). `Monkey.kt` does random
actions from a seed, `Conv.kt` tests the converter and damaged files. Paths are fixed: this folder is expected at
`/tmp/rig`, a Kotlin compiler at `/tmp/kc/package`, and H.264/AAC sample films at `/tmp/cv`, where `long.mkv` is ten
minutes long.
