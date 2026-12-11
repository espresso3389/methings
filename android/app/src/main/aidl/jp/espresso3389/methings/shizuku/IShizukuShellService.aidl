package jp.espresso3389.methings.shizuku;

interface IShizukuShellService {
    void destroy() = 16777114;
    String exec(String command, int timeoutSec) = 1;
}
