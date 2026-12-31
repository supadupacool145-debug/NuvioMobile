@file:Suppress("unused","UNUSED_PARAMETER")
package com.google.android.gms.cast.framework
import android.content.Context
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import java.util.concurrent.Executor
class Device(val friendlyName:String)
class CastSession(val remoteMediaClient:RemoteMediaClient?){ var isConnected=true; val castDevice:Device?=Device("Bedroom TV") }
interface SessionManagerListener<T>{ fun onSessionStarted(session:T,sessionId:String); fun onSessionResumed(session:T,wasSuspended:Boolean); fun onSessionEnded(session:T,error:Int); fun onSessionStarting(session:T); fun onSessionStartFailed(session:T,error:Int); fun onSessionEnding(session:T); fun onSessionResuming(session:T,sessionId:String); fun onSessionResumeFailed(session:T,error:Int); fun onSessionSuspended(session:T,reason:Int) }
class SessionManager { val listeners=ArrayList<SessionManagerListener<CastSession>>(); var currentCastSession:CastSession?=null; fun addSessionManagerListener(l:SessionManagerListener<CastSession>,c:Class<CastSession>){listeners+=l} }
class Task(val c:CastContext){ fun addOnSuccessListener(f:(CastContext)->Unit)=apply{f(c)}; fun addOnFailureListener(f:(Exception)->Unit)=this }
class CastContext { val sessionManager=SessionManager(); fun getCastReasonCodeForCastStatusCode(i:Int)=when(i){2055->3;2152->5;15->7;7->8;else->0}
 companion object { val it=CastContext(); fun getSharedInstance(c:Context)=it; fun getSharedInstance(c:Context,e:Executor)=Task(it) } }

object CastReasonCodes { const val SESSION_START_FAILED=4; const val SESSION_RESUME_FAILED=5; const val CAST_SOCKET_ERROR=6; const val CAST_TIMEOUT=7; const val NETWORK_ERROR=8 }
