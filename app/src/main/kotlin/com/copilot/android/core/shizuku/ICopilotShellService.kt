package com.copilot.android.core.shizuku

import android.os.Binder
import android.os.IBinder
import android.os.Parcel

/**
 * Binder interface for [CopilotShellService].
 *
 * This replaces the former `.aidl` definition: the SDK `aidl` compiler is an
 * x86_64-only binary and cannot run on aarch64 build hosts, while this
 * single-method interface is simple enough to implement directly. The wire
 * format is identical to what AIDL generates — interface-descriptor token +
 * `writeString`/`readString` on transaction code 1 — so both sides (app
 * process and Shizuku-hosted service) interoperate unchanged.
 */
interface ICopilotShellService {

    /** Runs [command] via `sh -c` as the Shizuku user (shell/root). */
    fun exec(command: String): String

    /** Server-side base class; extend and implement [exec]. */
    abstract class Stub : Binder(), ICopilotShellService {

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
            when (code) {
                TRANSACTION_EXEC -> {
                    data.enforceInterface(DESCRIPTOR)
                    val result = exec(data.readString().orEmpty())
                    reply?.writeString(result)
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }

        companion object {
            @JvmStatic
            fun `asInterface`(binder: IBinder): ICopilotShellService? =
                if (binder is Stub) binder else Proxy(binder)
        }
    }

    /** Client-side proxy that marshals calls across the binder. */
    private class Proxy(private val remote: IBinder) : ICopilotShellService {
        override fun exec(command: String): String {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(command)
                remote.transact(TRANSACTION_EXEC, data, reply, 0)
                reply.readException()
                reply.readString().orEmpty()
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    private companion object {
        const val DESCRIPTOR = "com.copilot.android.core.shizuku.ICopilotShellService"
        const val TRANSACTION_EXEC = 1
    }
}
