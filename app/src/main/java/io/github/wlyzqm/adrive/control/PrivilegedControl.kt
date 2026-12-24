package io.github.wlyzqm.adrive.control

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.IBinder
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

// The PNG can be much larger than a Binder transaction. Stream through a reliable
// pipe, which reports a command failure to the reader at end of stream.
internal class CommandRunner(private val root: Boolean) : Closeable {
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private var process: Process? = null

    @Synchronized
    fun open(op: String, parameters: Array<out String>): ParcelFileDescriptor {
        check(!timer.isShutdown) { "会话已停止" }
        val command = Commands.arguments(op, parameters)
        val argv = if (root) listOf("su", "-c", "exec " + command.joinToString(" ")) else command
        val builder = ProcessBuilder(argv)
        if (op == "screenshot") builder.redirectError(File("/dev/null")) else builder.redirectErrorStream(true)
        val (read, write) = ParcelFileDescriptor.createReliablePipe()
        val child = try {
            builder.start()
        } catch (e: Exception) {
            read.close()
            write.close()
            throw e
        }
        process = child
        val deadline = timer.schedule({
            val message = if (op == "launch") "启动超时，请先核对前台应用" else "执行超时"
            runCatching { write.closeWithError(message) }
            child.destroyForcibly()
        }, 10, TimeUnit.SECONDS)
        thread(name = "aDrive-output") {
            try {
                val output = ParcelFileDescriptor.AutoCloseOutputStream(write)
                if (op == "launch") {
                    // Classify before closing the reliable pipe. Never send raw am output to the Agent.
                    val report = child.inputStream.use { commandOutput(it).first }
                    Commands.launchFailure(child.waitFor(), report)?.let { error(it) }
                } else {
                    child.inputStream.use { it.copyTo(output) }
                    val code = child.waitFor()
                    check(code == 0) { "系统操作失败（退出码 $code）" }
                }
                output.close()
            } catch (e: Exception) {
                runCatching { write.closeWithError(e.message ?: "执行失败") }
            } finally {
                deadline.cancel(false)
                child.destroyForcibly()
            }
        }
        return read
    }

    @Synchronized
    override fun close() {
        timer.shutdownNow()
        process?.destroyForcibly()
        process = null
    }
}

// Constructed by Shizuku via its public no-argument constructor in a separate process.
class DriveUserService : IControlService.Stub() {
    private val commands = CommandRunner(root = false)
    private val diagnostics = DeviceRunner()
    override fun execute(operation: String, parameters: Array<String>) = commands.open(operation, parameters)
    override fun diagnostic(parameters: Array<String>): String {
        val uid = android.os.Process.myUid()
        check(uid == 0 || uid == 2000) { "无法确认 Shizuku 身份" }
        return diagnostics.run(parameters.toList(), elevated = false, shellService = uid == 2000)
    }
    override fun destroy() {
        diagnostics.close()
        commands.close()
        exitProcess(0)
    }
}

internal class PrivilegedControl(context: Context, root: Boolean) : Closeable, ServiceConnection {
    private val local = if (root) CommandRunner(root = true) else null
    private val diagnostics = if (root) DeviceRunner() else null
    private val args = Shizuku.UserServiceArgs(ComponentName(context, DriveUserService::class.java))
        .daemon(false).processNameSuffix("control")
    private val remote = CompletableFuture<IControlService>()
    private var bound = false
    @Volatile private var closed = false

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        remote.complete(IControlService.Stub.asInterface(service))
    }

    override fun onServiceDisconnected(name: ComponentName) {
        remote.completeExceptionally(IllegalStateException("Shizuku 服务已断开"))
    }

    @Synchronized
    private fun bind() {
        check(!closed && AccessState.shizukuReady()) { "Shizuku 未连接或未授权" }
        if (!bound) {
            Shizuku.bindUserService(args, this)
            bound = true
        }
    }

    private fun service(): IControlService {
        bind()
        val service = remote.get(6, TimeUnit.SECONDS)
        check(!closed && service.asBinder().pingBinder()) { "Shizuku 服务已断开" }
        return service
    }

    fun command(item: DeviceInvocation, access: CommandAccess): JSONObject {
        val response = if (diagnostics != null) {
            diagnostics.run(item.tokens, item.elevated, shellService = false) { access.state == "granted" }
        } else {
            check(!item.elevated) { "Shizuku 不接受 Root 命令" }
            service().diagnostic(item.tokens.toTypedArray())
        }
        return JSONObject(response)
    }

    fun revokeRoot() = diagnostics?.cancel()

    private fun stream(op: String, inputs: Array<out String>): InputStream {
        val fd = local?.open(op, inputs) ?: service().execute(op, inputs)
        return ParcelFileDescriptor.AutoCloseInputStream(fd)
    }

    fun screenshot(): Bitmap = stream("screenshot", emptyArray()).use { input ->
        val result = BitmapFactory.decodeStream(input) ?: error("无法解码截图")
        // Finish the stream so that a late failure of screencap is also surfaced.
        val tail = ByteArray(4096)
        while (input.read(tail) != -1) Unit
        result
    }

    fun run(op: String, vararg inputs: String): String {
        val output = stream(op, inputs).bufferedReader().use { it.readText() }
        check(output.lineSequence().none { it.startsWith("Error") || it.startsWith("Exception") }) {
            "系统报告操作失败，请核对当前屏幕"
        }
        return output
    }

    @Synchronized
    override fun close() {
        closed = true
        diagnostics?.close()
        local?.close()
        remote.cancel(true)
        if (bound) {
            bound = false
            runCatching { Shizuku.unbindUserService(args, this, true) }
        }
    }
}
