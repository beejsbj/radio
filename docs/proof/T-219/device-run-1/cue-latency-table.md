
### event -> first cue frame written to the audio track (ms)

| cue | runs | median | worst | best |
|---|---|---|---|---|
| done | 10 | 38.3 | 42.0 | 34.8 |
| heard-you | 10 | 38.9 | 53.2 | 35.7 |
| needs-yes-or-no | 10 | 40.5 | 48.9 | 34.2 |
| no-signal | 10 | 39.5 | 58.1 | 31.3 |
| switched-to-direct | 10 | 36.0 | 49.9 | 30.2 |
| working | 10 | 37.8 | 50.6 | 32.8 |
| **all cues** | 60 | 38.5 | 58.1 | 30.2 |

### event -> first cue frame presented by the audio system (AudioTrack.getTimestamp) (ms)

| cue | runs | median | worst | best |
|---|---|---|---|---|
| done | 10 | 63.5 | 65.8 | 59.3 |
| heard-you | 10 | 66.1 | 160.9 | 58.1 |
| needs-yes-or-no | 10 | 161.0 | 165.9 | 152.6 |
| no-signal | 10 | 63.6 | 81.8 | 55.4 |
| switched-to-direct | 10 | 61.8 | 74.4 | 54.7 |
| working | 10 | 62.6 | 75.0 | 58.7 |
| **all cues** | 60 | 64.5 | 165.9 | 54.7 |

### presented, split by how long the audio output had been idle before the cue (ms)

| output idle before the cue | runs | median | worst | best |
|---|---|---|---|---|
| under 3 s (output still awake) | 0 | - | - | - |
| 3 s or more (output had gone to standby) | 60 | 64.5 | 165.9 | 54.7 |
