#!/bin/bash
# run.sh <source dir> <name> [scenario]
cd /tmp/rig; S=$1; N=$2; CP=/tmp/kc/package/lib/kotlinx-coroutines-core-jvm.jar
if [ -z "$NOBUILD" ]; then /tmp/kc/package/bin/kotlinc -nowarn -cp $CP stubs/*.kt $S/convert/*.kt $S/Cast{Http,ContentType,Subtitles,PlayIntent,RelayServer,SessionManager,AudioTranscoder}.kt Tv.kt Scen.kt -d $N.jar 2>&1 | grep -v "^Picked\|^warning"; fi
mkdir -p svc/META-INF/services; cp META-INF/services/* svc/META-INF/services/
timeout 1500 /usr/bin/java -Xmx400m -cp svc:$N.jar:$CP:/tmp/kc/package/lib/kotlin-stdlib.jar ScenKt $3 2>&1 | grep -v ^Picked
