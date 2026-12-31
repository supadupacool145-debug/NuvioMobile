cd /tmp/rig; CP=/tmp/kc/package/lib/kotlinx-coroutines-core-jvm.jar
b(){ /tmp/kc/package/bin/kotlinc -nowarn -cp $CP stubs/*.kt $1/convert/*.kt $1/Cast{Http,ContentType,Subtitles,PlayIntent,RelayServer,SessionManager,AudioTranscoder,Log}.kt Tv.kt Scen.kt Monkey.kt Conv.kt -d $2.jar 2>&1 | grep -v "^Picked"; }
r(){ Q=1 timeout ${T:-560} java -Xmx400m -cp svc:$1.jar:$CP:/tmp/kc/package/lib/kotlin-stdlib.jar $2 "$3"; }
