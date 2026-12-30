package android.util
object Log { val lines=java.util.concurrent.ConcurrentLinkedQueue<String>(); private val t0=System.nanoTime(); private fun p(s:String):Int{ val x="%7.1fs %s".format((System.nanoTime()-t0)/1e9,s); lines+=x; if(System.getenv("Q")==null) println("   app$x"); return 0}
 fun i(t:String,m:String)=p(m); fun w(t:String,m:String)=p("W $m"); fun w(t:String,m:String,e:Throwable)=p("W $m: $e") }
