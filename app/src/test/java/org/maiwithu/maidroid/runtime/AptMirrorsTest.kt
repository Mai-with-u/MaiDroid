package org.maiwithu.maidroid.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maiwithu.maidroid.ssh.ContainerSshScripts

class AptMirrorsTest {
    @Test fun bundledAptListsDoNotReplaceFreshRepositoryMetadata() {
        assertTrue(RuntimeAssets.isBundledAptList("./var/lib/apt/lists/deb.debian.org_debian_dists_bookworm_InRelease"))
        assertTrue(RuntimeAssets.isBundledAptList("var/lib/apt/lists/example_Packages"))
        assertFalse(RuntimeAssets.isBundledAptList("./var/lib/dpkg/status"))
        assertFalse(RuntimeAssets.isBundledAptList("./var/lib/apt/extended_states"))
    }

    @Test fun interruptedSetupRevalidatesOnlyReleaseHeadersAndFallsBackOnExpiredMirror() {
        val shell = if (java.io.File.separatorChar == '\\') "C:/Program Files/Git/bin/bash.exe" else "/bin/bash"
        org.junit.Assume.assumeTrue(java.io.File(shell).isFile)
        val configure = ContainerSetupScripts.configureAptMirror(AptMirrors.ALL.take(2)).body
            .replace("/etc/apt/", "./etc/").replace("/tmp/", "./").replace("/var/lib/apt/", "./")
        val fixture = """
            set -e
            work="${'$'}(mktemp -d)"
            cd "${'$'}work"
            trap 'rm -rf "${'$'}work"' EXIT
            mkdir -p lists/partial
            echo signed > lists/a_InRelease
            echo signed > lists/b_Release
            touch -d @0 lists/a_InRelease
            for f in lists/lock lists/partial/c_InRelease lists/a_Packages; do
                echo keep > "${'$'}f"
            done
            $configure
            for f in lists/a_InRelease lists/b_Release; do
                test "${'$'}(cat "${'$'}f")" = signed
                test "${'$'}(stat -c %Y "${'$'}f")" = 0
            done
            dpkg() { :; }
            apt-get() {
                case "${'$'}*" in
                    *update)
                        echo attempt >> attempts
                        if grep -q tuna etc/sources.list; then
                            echo 'E: Release file for http://example.org/InRelease is expired (invalid since 162d 5h).'
                            return 100
                        fi;;
                    *) echo installed > result;;
                esac
            }
            maidroid_apt_install git
            test "${'$'}(wc -l < attempts)" -eq 2
            test "${'$'}(cat result)" = installed
            for f in lists/lock lists/partial/c_InRelease lists/a_Packages; do
                test "${'$'}(cat "${'$'}f")" = keep
                test "${'$'}(stat -c %Y "${'$'}f")" -gt 0
            done
        """.trimIndent()
        val proc = ProcessBuilder(shell, "-s").redirectErrorStream(true).start()
        proc.outputStream.bufferedWriter().use { it.write(fixture + "\n") }
        val log = proc.inputStream.bufferedReader().readText()
        assertEquals(log, 0, proc.waitFor())
    }

    @Test fun interruptedInstallResumesWithoutChangingTrustOrRemovingPackages() {
        val shell = if (java.io.File.separatorChar == '\\') "C:/Program Files/Git/bin/bash.exe" else "/bin/sh"
        org.junit.Assume.assumeTrue(java.io.File(shell).isFile)
        val functions = AptMirrors.shellFunctions(AptMirrors.ALL.take(1))
            .replace("/etc/apt/", "./").replace("/tmp/", "./").replace("/var/lib/apt/", "./")
        val ssh = ContainerSshScripts.configure(8022, "example").body
        assertFalse("mv /var/lib/dpkg/status-new" in ssh)
        assertFalse("sed -i" in ssh.substringBefore("if ! grep -q '^sshd:'"))
        assertTrue("dpkg-query" in ssh)
        assertFalse("allow-unauthenticated" in functions)
        val fixture = """
            work="${'$'}(mktemp -d)" || exit 1
            cd "${'$'}work" || exit 1
            trap 'rm -rf "${'$'}work"' EXIT
            $functions
            sleep() { :; }
            dpkg() { echo configure >> actions; }
            apt-get() {
                case "${'$'}*" in
                    *update)
                        if [ "${'$'}mode" = badsig ]; then echo 'E: invalid signature'; return 1; fi
                        if [ "${'$'}mode" = offline ]; then echo 'Failed to fetch'; return 1; fi
                        if [ "${'$'}mode" = verifier ]; then echo 'Unknown error executing apt-key'; return 1; fi
                        return 0;;
                    *--no-remove*)
                        if [ ! -e partial ]; then touch partial; echo Killed; return 137; fi
                        echo installed >> actions;;
                    *) return 1;;
                esac
            }
            maidroid_apt_write_sources 'http://mirrors.tuna.tsinghua.edu.cn'
            maidroid_apt_install git
            rc=${'$'}?
            cat actions
            exit ${'$'}rc
        """.trimIndent()
        for (mode in listOf("kill", "verifier", "badsig", "offline")) {
            val pb = ProcessBuilder(shell, "-s").redirectErrorStream(true)
            pb.environment()["mode"] = mode
            val proc = pb.start()
            proc.outputStream.bufferedWriter().use { it.write(fixture + "\n") }
            val log = proc.inputStream.bufferedReader().readText()
            assertEquals(log, if (mode == "kill") 0 else 1, proc.waitFor())
            assertEquals(log, if (mode == "kill") 3 else if (mode == "verifier") 2 else 1,
                log.lines().count { it == "configure" })
            assertEquals(mode == "kill", "installed" in log)
        }
    }

    @Test
    fun `oobe writes the default mirror and install falls back through every mirror`() {
        assertEquals("http://mirrors.tuna.tsinghua.edu.cn", AptMirrors.DEFAULT.baseUrl)
        // rootfs 刚解包时还没有 CA 证书，源必须是 http
        assertTrue(AptMirrors.ALL.all { it.baseUrl.startsWith("http://") })

        val functions = AptMirrors.shellFunctions()
        AptMirrors.ALL.forEach { mirror ->
            assertTrue(functions.contains("'${mirror.baseUrl}') printf '%s' '${mirror.name}' ;;"))
        }

        val mirror = ContainerSetupScripts.configureAptMirror().body
        assertTrue(mirror.contains("maidroid_apt_write_sources 'http://mirrors.tuna.tsinghua.edu.cn'"))

        val install = ContainerSetupScripts.installSystemDependencies().body
        assertTrue(install.contains("maidroid_apt_install git ca-certificates curl"))
        assertTrue(install.contains("${AptMirrors.allNames}都试过了"))
    }

    @Test
    fun `apt gives up on a stalled download after thirty seconds`() {
        val functions = AptMirrors.shellFunctions()

        assertTrue(
            functions.contains(
                "apt-get -o Dir::Etc::sourcelist=\"${'$'}apt_work/sources.list\" -o Acquire::http::Pipeline-Depth=0 -o Acquire::http::Timeout=30 --error-on=any update"
            )
        )
        assertTrue(
            functions.contains(
                "apt-get -o Dir::Etc::sourcelist=\"${'$'}apt_work/sources.list\" -o Acquire::http::Timeout=30 install -y -f --no-install-recommends"
            )
        )
        assertTrue(functions.contains("cp /etc/apt/sources.list \"${'$'}apt_work/sources.list\""))
        // NapCat 安装器自己调的 apt-get 读这份配置
        assertTrue(functions.contains("'Acquire::http::Timeout \"30\";'"))
        assertTrue(ContainerSetupScripts.configureAptMirror().body.contains("maidroid_apt_write_network_conf\n"))
    }

    @Test
    fun `only download failures switch mirrors`() {
        val functions = AptMirrors.shellFunctions()
        val fetchCheck = functions.substringAfter("maidroid_apt_fetch_failed() {").substringBefore("\n}")

        assertTrue(fetchCheck.contains("Hash Sum mismatch"))
        assertTrue(fetchCheck.contains("Temporary failure resolving"))
        assertTrue(fetchCheck.contains("Unable to locate package"))
        // 空间满、手机时间不对时换源也没用，先排除掉
        val excluded = fetchCheck.lineSequence().first { it.contains("grep -qiE") }
        assertTrue(excluded.contains("No space left on device"))
        assertTrue(excluded.contains("is not valid yet"))
        assertFalse(excluded.contains("Hash Sum mismatch"))
    }

    @Test
    fun `ssh install uses the same fallback`() {
        val ssh = ContainerSshScripts.configure(port = 8022, rootPassword = "pw").body
        assertTrue(ssh.contains("maidroid_apt_install openssh-server"))
        assertTrue(ssh.startsWith(AptMirrors.shellFunctions()))
    }

    @Test
    fun `custom mirror list with subpath preserves full base url regex and sources format`() {
        val custom = listOf(AptMirror("自建源", "http://192.168.1.5/mirror/apt")) + AptMirrors.ALL
        val shell = AptMirrors.shellFunctions(custom)

        assertTrue(shell.contains("'http://192.168.1.5/mirror/apt') printf '%s' '自建源' ;;"))
        // 正则支持匹配带多段子路径的镜像根地址
        assertTrue(shell.contains("https\\{0,1\\}://[^ ]*"))
        val sources = AptMirrors.sourcesListContent("http://192.168.1.5/mirror/apt/", "bookworm")
        assertTrue(sources.contains("deb http://192.168.1.5/mirror/apt/debian bookworm main contrib"))
        assertTrue(sources.contains("deb http://192.168.1.5/mirror/apt/debian-security bookworm-security main contrib"))
    }
}
