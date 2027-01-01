package hev.htproxy

/** JNI binding; package, class and method names are fixed by hev-jni.c. */
@Suppress("FunctionName")
class TProxyService {
    external fun TProxyStartService(configPath: String, fd: Int): Boolean
    external fun TProxyStopService(): Boolean
    external fun TProxyIsRunning(): Boolean
    external fun TProxyGetStats(): LongArray

    companion object {
        init { System.loadLibrary("hev-socks5-tunnel") }
    }
}
