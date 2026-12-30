@file:OptIn(kotlinx.coroutines.InternalCoroutinesApi::class)
package rig
import kotlinx.coroutines.*
import java.util.concurrent.*
import kotlin.coroutines.CoroutineContext
object MainThread { @Volatile var thread:Thread?=null; val pool=Executors.newSingleThreadScheduledExecutor{ Thread(it,"main").also{t->thread=t; t.isDaemon=true} } }
class D: MainCoroutineDispatcher(), Delay { override fun dispatch(context:CoroutineContext, block:Runnable){ MainThread.pool.execute{ try{block.run()}catch(e:Throwable){ e.printStackTrace(); crashes+=e } } }
 override val immediate:MainCoroutineDispatcher = object:MainCoroutineDispatcher(),Delay{ override val immediate get()=this; override fun isDispatchNeeded(context:CoroutineContext)=Thread.currentThread()!==MainThread.thread; override fun dispatch(context:CoroutineContext,block:Runnable)=this@D.dispatch(context,block); override fun scheduleResumeAfterDelay(timeMillis:Long,continuation:CancellableContinuation<Unit>)=this@D.scheduleResumeAfterDelay(timeMillis,continuation) }
 override fun scheduleResumeAfterDelay(timeMillis:Long,continuation:CancellableContinuation<Unit>){ MainThread.pool.schedule({ with(continuation){ this@D.resumeUndispatched(Unit) } },timeMillis,TimeUnit.MILLISECONDS) }
 companion object { val crashes=ConcurrentLinkedQueue<Throwable>() } }
class F: kotlinx.coroutines.internal.MainDispatcherFactory { override val loadPriority=1; override fun createDispatcher(allFactories:List<kotlinx.coroutines.internal.MainDispatcherFactory>)=D() }
