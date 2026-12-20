package com.pdfutil.common.core.utils;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * awaitCapture：并发排空 + 真超时。回归同步 readLine 读到 EOF 再 waitFor
 * 时子进程挂死超时失效的问题。用当前 JVM 的 java 命令做子进程，不依赖外部工具。
 */
class ProcessManagerAwaitCaptureTest {

    private static List<String> javaCommand(String code) {
        String java = System.getProperty("java.home") + "/bin/java";
        String testClasses = new java.io.File(AwaitCaptureProbe.class.getProtectionDomain()
                .getCodeSource().getLocation().getPath()).getPath();
        return Arrays.asList(java, "-cp", testClasses,
                AwaitCaptureProbe.class.getName(), code);
    }

    @Test
    void capturesStdoutAndExitCode() throws Exception {
        Process process = new ProcessBuilder(javaCommand("out")).redirectErrorStream(true).start();
        ProcessManager.ProcessResult result =
                ProcessManager.awaitCapture(process, 30, "捕获输出", true);
        assertEquals(0, result.getExitCode());
        assertTrue(result.getStdout().contains("hello-stdout"));
    }

    @Test
    void capturesStderrSeparatelyWhenNotMerged() throws Exception {
        Process process = new ProcessBuilder(javaCommand("err")).start();
        ProcessManager.ProcessResult result =
                ProcessManager.awaitCapture(process, 30, "捕获错误流", false);
        assertEquals(3, result.getExitCode());
        assertTrue(result.getStderr().contains("hello-stderr"));
    }

    @Test
    void timeoutKillsHungProcessInsteadOfBlockingOnRead() throws Exception {
        Process process = new ProcessBuilder(javaCommand("hang")).redirectErrorStream(true).start();
        long start = System.currentTimeMillis();
        IOException e = assertThrows(IOException.class,
                () -> ProcessManager.awaitCapture(process, 2, "挂死进程", true));
        assertTrue(e.getMessage().contains("超时"));
        assertTrue(System.currentTimeMillis() - start < 20_000, "超时应及时返回而非等 EOF");
        assertTrue(!process.isAlive(), "超时后子进程应被强杀");
    }

    /** 子进程探针：按参数输出或挂死。 */
    public static class AwaitCaptureProbe {
        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "out":
                    System.out.println("hello-stdout");
                    break;
                case "err":
                    System.err.println("hello-stderr");
                    System.exit(3);
                    break;
                default:
                    System.out.println("started");
                    System.out.flush();
                    Thread.sleep(120_000);
            }
        }
    }
}
