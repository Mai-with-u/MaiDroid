package org.maiwithu.maidroid.maibot

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maiwithu.maidroid.runtime.GitHubMirror

class UvPinTest {
    @Test
    fun finalCopyFailureOverridesEarlierHttpAndDoesNotCycleSources() {
        val output = "HTTP status client error (429 Too Many Requests)\n[自动修复] 重试\n" +
            "error: Failed to download and build jieba\ncause: failed to copy file from /root/.cache/uv/archive: os error 2"
        val failure = MaiBotDependencyStep.Packages.failure(org.maiwithu.maidroid.runtime.ContainerCommandResult(1, output))
        assertEquals("UV-SYNC/UV-COPY", failure.code)
        val shell = if (File.separatorChar == '\\') "C:/Program Files/Git/bin/bash.exe" else "/bin/sh"
        org.junit.Assume.assumeTrue(File(shell).isFile)
        val body = MaiBotScripts.syncDependencies().body.replace("/opt/MaiBot", ".").replace("/root/", "./")
        val fixture = """
            HOME="$(mktemp -d)" || exit 1
            cd "${'$'}HOME" || exit 1
            trap 'rm -rf "${'$'}HOME"' EXIT
            mkdir .venv && touch .venv/keep
            uv() {
                if [ "$1" = --version ]; then echo 'uv 0.13.0'; return 0; fi
                echo "attempt ${'$'}UV_CONCURRENT_DOWNLOADS"
                if [ "${'$'}mode" = unknown ]; then
                    echo "unexpected failure"
                elif [ "${'$'}mode" = damaged ]; then
                    [ ! -f .venv/keep ] && return 0
                    echo "not a valid virtual environment"
                elif [ "${'$'}mode" = http ]; then
                    [ "${'$'}UV_CONCURRENT_DOWNLOADS" = 1 ] && return 0
                    echo 'HTTP status client error (429 Too Many Requests)'
                else
                    echo 'Failed to download and build jieba'
                    echo 'failed to copy file from ./.cache/uv/archive: os error 2'
                fi
                return 1
            }
            (
            $body
            )
            rc=${'$'}?
            if [ "${'$'}mode" != damaged ]; then test -f .venv/keep || exit 99; fi
            exit ${'$'}rc
        """.trimIndent()
        for (mode in listOf("copy", "http", "unknown", "damaged")) {
            val pb = ProcessBuilder(shell, "-s").redirectErrorStream(true)
            pb.environment()["mode"] = mode
            val proc = pb.start()
            proc.outputStream.bufferedWriter().use { it.write(fixture + "\n") }
            val log = proc.inputStream.bufferedReader().readText()
            assertEquals(log, if (mode in listOf("copy", "unknown")) 1 else 0, proc.waitFor())
            assertEquals(log, if (mode == "unknown") 1 else 2, log.lines().count { it.startsWith("attempt ") })
        }
    }

    @Test
    fun installationAndSyncUsePinnedTools() {
        val script = MaiBotScripts.installUv().body
        assertTrue(script.contains("https://astral.sh/uv/0.13.0/install.sh"))
        assertTrue(script.contains("releases/download/0.13.0/uv-installer.sh"))
        val sync = MaiBotScripts.syncDependencies().body
        assertTrue(sync.contains("UV_PYTHON='3.13'"))
        assertTrue(sync.contains("UV_LINK_MODE=copy"))
    }

    @Test
    fun oldContainersConvergeAndRejectIncorrectDownloads() {
        val shell = if (File.separatorChar == '\\') "C:/Program Files/Git/bin/bash.exe" else "/bin/sh"
        org.junit.Assume.assumeTrue(File(shell).isFile)
        val mirrors = listOf(GitHubMirror("直连", ""))
        val body = MaiBotScripts.installUv(mirrors).body
        val launch = MaiBotScripts.launch().body.replace("/opt/MaiBot", ".")
        assertTrue("启动不能等待网络", "curl " !in launch && "uv-installer" !in launch)
        // 隔离 HOME，用本地脚本模拟官方安装器，禁止实际联网。
        val fixture = """
            HOME="${'$'}(mktemp -d)" || exit 1
            export HOME
            # Git Bash 不支持 Linux 的文件 fsync，单独验证安装、替换和启动顺序。
            case "$(uname)" in MINGW*|MSYS*) sync() { return 0; } ;; esac
            trap 'rm -rf "${'$'}HOME"' EXIT
            cd "${'$'}HOME" || exit 1
            mkdir -p "${'$'}HOME/.local/bin"
            bin="${'$'}HOME/.local/bin/uv"
            write_uv() {
                printf '#!/bin/sh\necho "uv %s (build)"\n' "${'$'}1" > "${'$'}bin"
                chmod +x "${'$'}bin"
            }
            curl() {
                if [ "${'$'}offline" = yes ]; then return 1; fi
                touch "${'$'}HOME/fetched"
                echo '#!/bin/sh' > "${'$'}3"
                echo '# astral-sh/uv' >> "${'$'}3"
                echo 'cp "${'$'}HOME/new" "${'$'}UV_UNMANAGED_INSTALL/uv" && cp "${'$'}HOME/new" "${'$'}UV_UNMANAGED_INSTALL/uvx"' >> "${'$'}3"
            }
            write_uv "${'$'}2"
            mv "${'$'}bin" "${'$'}HOME/new"
            if [ -n "${'$'}1" ]; then write_uv "${'$'}1"; fi
            (
            if [ "${'$'}3" = launch ]; then
                mkdir -p .venv/bin
                printf '#!/bin/sh\necho started > started\n' > .venv/bin/python
                chmod +x .venv/bin/python
                if [ "${'$'}2" = offline ]; then offline=yes; fi
                $launch
            else
                $body
            fi
            )
            result=${'$'}?
            if [ "${'$'}1" = 0.13.0 ] && [ -f "${'$'}HOME/fetched" ]; then exit 3; fi
            if [ "${'$'}3" = launch ]; then
                [ -f started ] && [ ! -f fetched ] || exit 5
                exit "${'$'}result"
            fi
            if [ "${'$'}result" != 0 ] || [ "${'$'}2" = offline ]; then
                "${'$'}bin" --version | grep -F "uv ${'$'}1 (" || exit 6
            else
                "${'$'}bin" --version | grep -F 'uv 0.13.0 (' || exit 4
            fi
            exit "${'$'}result"
        """.trimIndent()
        fun check(old: String, downloaded: String, expected: Int, mode: String = "install") {
            val process = ProcessBuilder(shell, "-s", "--", old, downloaded, mode).redirectErrorStream(true).start()
            process.outputStream.bufferedWriter().use { it.write(fixture + "\n") }
            val log = process.inputStream.bufferedReader().readText()
            assertEquals(log, expected, process.waitFor())
        }
        check("0.13.15", "0.13.0", 0)
        check("0.13.0", "0.13.15", 0)
        check("", "0.13.0", 0)
        check("0.12.0", "0.13.01", 1)
        check("0.13.15", "0.13.0", 0, "launch")
        check("0.13.15", "offline", 0, "launch")
    }
}
