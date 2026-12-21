package org.maiwithu.maidroid.maibot.update

import org.maiwithu.maidroid.diagnostics.AUTO_FIX_LOG_PREFIX
import org.maiwithu.maidroid.maibot.MaiBotScripts
import org.maiwithu.maidroid.runtime.ContainerScript
import org.maiwithu.maidroid.runtime.GitHubMirror
import org.maiwithu.maidroid.runtime.GitHubMirrors
import org.maiwithu.maidroid.runtime.InContainerPaths
import org.maiwithu.maidroid.runtime.shellQuote

/**
 * 生成在线更新用到的三段容器命令。
 *
 * OOBE 以 `--depth=1` 经镜像克隆 MaiBot，origin 指向的可能是早已失效的镜像地址，
 * 所以这里不直接 `git pull`，而是每次都按镜像列表重新拉取上游分支到 origin/<分支>，
 * 再把工作区硬重置过去。上游 dev 分支有时会回退提交，强制拉取加硬重置也能跟着退回去，不会卡在快进失败上。
 * 切换版本通道（main / dev）走同一段脚本，只是拉取目标分支，最后把本地分支切过去。
 * 被 Git 忽略的配置、数据、插件和 .venv 不受影响；
 * 被改过的受版本管理文件直接还原为上游版本，不做备份：MaiDroid 不支持在手机上改 MaiBot 源码，
 * 用户在“文件”应用里误改的源码随更新自动恢复。
 */
internal object MaiBotUpdateScripts {
    // 统计“用户改过的源码”时排除 uv.lock：容器里 uv sync 会把它的源地址改写成国内镜像，
    // 这是 MaiDroid 自己改的，不算用户改动；重置时它照样还原，随后重装依赖时再次改写。
    private const val USER_CHANGES_PATHSPEC = "-- . ':(exclude)uv.lock'"

    // 上游登记数据库结构版本的文件和 MaiBot 的数据库，都是相对 MaiBot 仓库根目录的路径，见 schemaVersionScript。
    private const val SCHEMA_SOURCE_PATH = "src/common/database/migrations/builtin.py"
    private const val DATABASE_PATH = "data/MaiBot.db"

    // 解析 migrations/builtin.py 中的 LATEST_SCHEMA_VERSION：兼容 `LATEST_SCHEMA_VERSION = V55_SCHEMA_VERSION`
    // 常量别名、多跳赋值、类型注解（如 `: int` / `: Final[int]`）与纯整数写法，全部使用 POSIX awk 以便容器内外直接执行。
    internal val TARGET_SCHEMA_AWK =
        """
        {
            gsub(/\r/, "")
            sub(/#.*/, "")
            if (${'$'}0 ~ /^[ \t]*[A-Za-z_][A-Za-z0-9_]*([ \t]*:[^=]*)?[ \t]*=[ \t]*[A-Za-z0-9_]+[ \t]*${'$'}/) {
                line = ${'$'}0
                sub(/^[ \t]*/, "", line)
                eq = index(line, "=")
                lhs = substr(line, 1, eq - 1)
                sub(/:.*/, "", lhs)
                gsub(/[ \t]+/, "", lhs)
                rhs = substr(line, eq + 1)
                gsub(/[ \t]+/, "", rhs)
                has_val = 0
                val = 0
                if (rhs ~ /^[0-9]+${'$'}/) {
                    val = rhs + 0
                    has_val = 1
                } else if (rhs in vals) {
                    val = vals[rhs]
                    has_val = 1
                } else if (rhs ~ /^V[0-9]+_SCHEMA_VERSION${'$'}/) {
                    tmp = rhs
                    sub(/^V/, "", tmp)
                    sub(/_SCHEMA_VERSION${'$'}/, "", tmp)
                    val = tmp + 0
                    has_val = 1
                }
                if (has_val) {
                    vals[lhs] = val
                    if (lhs ~ /^V[0-9]+_SCHEMA_VERSION${'$'}/ && val > max_v) {
                        max_v = val
                    }
                }
                if (lhs == "LATEST_SCHEMA_VERSION") {
                    saw_latest = 1
                }
            } else if (${'$'}0 ~ /^[ \t]*LATEST_SCHEMA_VERSION([ \t]*:[^=]*)?[ \t]*=/) {
                saw_latest = 1
            }
        }
        END {
            if ("LATEST_SCHEMA_VERSION" in vals) {
                print vals["LATEST_SCHEMA_VERSION"]
            } else if (saw_latest && max_v > 0) {
                print max_v
            }
        }
        """.trimIndent()

    /**
     * 动源码之前记下要切到的分支和提交（一行“分支 提交”）。在线更新、切换通道、自动升级成功后由宿主侧删掉；
     * 做到一半应用闪退、被系统结束或断电时它还在，下次打开时 UpdateJournal 照着它把源码切完、依赖装完。
     */
    const val UPDATE_PENDING_FILE = "/root/.maidroid/maibot-update-pending"

    // 仅在隔离的 /opt 中调用，不读取原仓库的远端、分支或配置。
    fun cloneOfficial(channel: MaiBotChannel, mirrors: List<GitHubMirror>) = ContainerScript(
        GitHubMirrors.shellFunctions(mirrors) + "\n" + """
            set -e
            maidroid_github_clone ${shellQuote(MaiBotScripts.REPOSITORY_URL)} /opt/MaiBot \
                -c core.createObject=rename --branch ${channel.branch} --single-branch --depth=1
            git -C /opt/MaiBot cat-file -e 'HEAD^{commit}'
        """.trimIndent()
    )

    // 只读取已复制的数据库。无法判断版本时不替换当前安装。
    fun verifyOfficial() = script(
        repositoryPrelude(),
        """
        remote_ref=HEAD
        git diff --quiet HEAD -- bot.py pyproject.toml src plugins
        /root/.local/bin/uv pip check --offline --python .venv/bin/python
        .venv/bin/python -I -c 'import sys, sqlite3, pathlib; assert sys.version_info[:2] == (3, 13); compile(pathlib.Path("bot.py").read_bytes(), "bot.py", "exec")'
        """.trimIndent(),
        schemaVersionScript(strict = true),
        refuseDatabaseDowngradeScript(),
        reportScript(includeLatest = false)
    )

    /** 只读当前安装的版本，不联网，MaiBot 运行中也能执行。 */
    fun installedRevision(): ContainerScript = script(
        repositoryPrelude(),
        reportScript(includeLatest = false)
    )

    /**
     * 拉取上游最新提交但不动工作区，MaiBot 运行中也能执行；顺带报出数据库结构版本，判断换过去会不会降级。
     * targetBranch 不为空时拉取的是那个分支（切换通道前的预检），打印的 BRANCH、LATEST 也是它的，不是当前分支的。
     */
    fun fetchLatest(
        targetBranch: String? = null,
        gitHubMirrors: List<GitHubMirror> = GitHubMirrors.ALL
    ): ContainerScript = script(
        GitHubMirrors.shellFunctions(gitHubMirrors),
        repositoryPrelude(targetBranch),
        staleGitLockScript(),
        fetchScript(),
        schemaVersionScript(),
        reportScript(includeLatest = true)
    )

    // 缺少仓库、Git 索引损坏或者旧提交缺对象时才重新获取 Git 元数据，不复制工作树。
    private const val REPAIR_DIR = "/root/.maidroid/maibot-git-repair"
    fun checkRepository() = script(
        repositoryPrelude(),
        "test -d .git && test ! -L .git && git cat-file -e 'HEAD^{commit}' || exit 3",
        "git ls-files --stage >/dev/null",
        "git fsck --connectivity-only --no-reflogs HEAD"
    )

    fun prepareRepository(channel: MaiBotChannel, mirrors: List<GitHubMirror>) = ContainerScript(
        GitHubMirrors.shellFunctions(mirrors) + "\n" + """
            set -e
            mkdir -p /opt/MaiBot $REPAIR_DIR
            test ! -L $REPAIR_DIR
            maidroid_github_clone ${shellQuote(MaiBotScripts.REPOSITORY_URL)} $REPAIR_DIR/repo \
                -c core.createObject=rename --no-checkout --branch ${channel.branch} --single-branch --depth=1
            cd $REPAIR_DIR/repo
            git fsck --connectivity-only HEAD
            git cat-file -e HEAD:bot.py
            git cat-file -e HEAD:pyproject.toml
            printf "%s=%s\n" ${MaiBotUpdateReportKeys.LATEST} "$(git log -1 --format='%H%x09%ct%x09%s' HEAD)"
        """.trimIndent()
    )

    // 交换过程被打断时，临时 .git 是否还在能区分两次改名的位置。
    private fun installRepository(target: GitRevision) = """
        set -e
        test ! -L $REPAIR_DIR
        if [ -d $REPAIR_DIR/repo/.git ]; then
            test "$(git -C $REPAIR_DIR/repo rev-parse HEAD)" = ${target.commit}
            if [ -e .git ] || [ -L .git ]; then
                test ! -e $REPAIR_DIR/old
                mv .git $REPAIR_DIR/old
                sync
            fi
            mv $REPAIR_DIR/repo/.git .git
            sync
        fi
        test "$(git rev-parse HEAD)" = ${target.commit}
    """.trimIndent()

    fun cleanupRepository() = ContainerScript(
        "test ! -L $REPAIR_DIR && rm -rf $REPAIR_DIR/repo $REPAIR_DIR/old"
    )

    // 在落下续装记录前检查确切提交，禁止 Git 覆盖用户目录。新仓库在临时目录中校验。
    fun preflight(plan: PendingUpdate): ContainerScript {
        val target = requireNotNull(plan.target)
        val gitDir = if (plan.stage == UpdateStage.RestoreGit) "export GIT_DIR=$REPAIR_DIR/repo/.git" else ""
        return script(
            "set -e\n$gitDir",
            """
            remote_ref=${target.commit}
            branch=${target.channel.branch}
            git cat-file -e "${'$'}remote_ref:bot.py"
            git cat-file -e "${'$'}remote_ref:pyproject.toml"
            for tree in HEAD "${'$'}remote_ref"; do
                protected="$(git ls-tree --name-only "${'$'}tree" -- host bots config data .env .venv)"
                if [ -n "${'$'}protected" ]; then echo '仓库跟踪了用户数据目录，已取消更新'; exit 1; fi
            done
            """.trimIndent(),
            schemaVersionScript(strict = true),
            refuseDatabaseDowngradeScript()
        )
    }

    // 只使用已落盘的目标 SHA。更新同分支、切换通道、回退旧版和中断后重试共用这个入口。
    fun checkout(plan: PendingUpdate): ContainerScript {
        val target = requireNotNull(plan.target)
        return script(
            if (plan.stage == UpdateStage.RestoreGit) installRepository(target) else "",
            repositoryPrelude(target.channel.branch),
            staleGitLockScript(),
            """
            remote_ref=${target.commit}
            git cat-file -e "${'$'}remote_ref^{commit}"
            if [ "${'$'}current_branch" = "${'$'}branch" ]; then
                git reset --hard "${'$'}remote_ref"
            else
                git checkout --force --no-track -B "${'$'}branch" "${'$'}remote_ref"
            fi
            test "$(git rev-parse HEAD)" = "${'$'}remote_ref"
            """.trimIndent(),
            reportScript(includeLatest = false)
        )
    }

    fun resumeInterrupted(): ContainerScript = script(
        repositoryPrelude(),
        staleGitLockScript(),
        """
        pending_branch=""
        pending_commit=""
        read -r pending_branch pending_commit < ${shellQuote(UPDATE_PENDING_FILE)} || true
        if [ -z "${'$'}pending_branch" ] || [ -z "${'$'}pending_commit" ] || ! git cat-file -e "${'$'}pending_commit^{commit}" 2>/dev/null; then
            printf "上次被打断的更新记录不完整，请在设置页“MaiBot 更新”里重新更新\n"
            exit 5
        fi
        branch="${'$'}pending_branch"
        printf "$AUTO_FIX_LOG_PREFIX 上次更新 MaiBot 时被打断了，接着切到 %s 分支的 %s\n" "${'$'}branch" "${'$'}(git rev-parse --short "${'$'}pending_commit")"
        git checkout --force --no-track -B "${'$'}branch" "${'$'}pending_commit"
        """.trimIndent(),
        reportScript(includeLatest = false)
    )

    private fun script(vararg parts: String): ContainerScript =
        ContainerScript(
            body = parts.joinToString("\n"),
            workingDirectory = InContainerPaths.MAIBOT_DIR
        )

    // 进入 MaiBot 仓库并确定要跟随的分支：切换通道时用目标分支，否则用当前分支，分离 HEAD 时退回上游默认分支 main。
    private fun repositoryPrelude(targetBranch: String? = null): String {
        val installDir = shellQuote(InContainerPaths.MAIBOT_DIR)
        val branchValue = targetBranch?.let(::shellQuote) ?: "\"${'$'}current_branch\""
        return """
        set -e
        install_dir=$installDir
        # proot 假 root 下仓库属主可能与当前用户不一致，git 会拒绝操作，这里只对 MaiBot 目录放行。
        export GIT_CONFIG_COUNT=1
        export GIT_CONFIG_KEY_0=safe.directory
        export GIT_CONFIG_VALUE_0="${'$'}install_dir"
        cd "${'$'}install_dir"
        if ! git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
            printf "[MaiBotUpdate] %s is not a git repository, online update is unavailable\n" "${'$'}install_dir"
            exit 3
        fi
        current_branch="${'$'}(git symbolic-ref --quiet --short HEAD 2>/dev/null || true)"
        branch=$branchValue
        if [ -z "${'$'}branch" ]; then
            branch=main
        fi
        remote_ref="refs/remotes/origin/${'$'}branch"

        maidroid_report_revision() {
            printf "%s=%s\n" "${'$'}1" "${'$'}(git log -1 --format='%H%x09%ct%x09%s' "${'$'}2")"
        }
        """.trimIndent()
    }

    // 拉取之前：上次 git 被打断（应用被系统结束、proot 被强杀）会在 .git 里留下 .lock 文件，
    // 之后每次 git 都报 “File exists / Another git process seems to be running”，点多少次更新都过不去。
    // 容器里没有正在跑的 git 时才删（MaiBot 自己检查更新时也会跑 git），删了哪些打在终端里。
    private fun staleGitLockScript(): String =
        """
        maidroid_git_running() {
            ps -eo args= | awk '{ name = ${'$'}1; sub(/.*\//, "", name); if (name == "git" || name ~ /^git-/) found = 1 } END { exit !found }'
        }
        if ! maidroid_git_running; then
            stale_locks="${'$'}(find .git -name '*.lock' -type f 2>/dev/null || true)"
            if [ -n "${'$'}stale_locks" ]; then
                printf "$AUTO_FIX_LOG_PREFIX 清掉上次 git 被打断留下的锁文件：\n%s\n" "${'$'}stale_locks"
                printf '%s\n' "${'$'}stale_locks" | while IFS= read -r stale_lock; do rm -f "${'$'}stale_lock"; done
            fi
        fi
        """.trimIndent()

    // 浅拉取只下载最新一个提交，手机流量和存储都更友好。
    private fun fetchScript(): String =
        """
        printf "[MaiBotUpdate] fetching %s from upstream\n" "${'$'}branch"
        maidroid_github_fetch ${shellQuote(MaiBotScripts.REPOSITORY_URL)} "+refs/heads/${'$'}branch:${'$'}remote_ref" --depth=1 --no-tags
        """.trimIndent()

    // MaiBot 的数据库迁移只能升级：库的版本（SQLite user_version）比代码支持的最新版本新时，启动直接报错退出
    // （上游 src/common/database/migrations/bootstrap.py）。1.4.x 全新用户的数据库放在 bots/*/data/MaiBot.db，
    // 这里同时遍历根目录 data/MaiBot.db 与所有 bots/*/data/MaiBot.db，取其中最高的 schema 版本号做比较：
    // - 目标代码支持到的版本：拉下来的提交里 migrations/builtin.py 的 LATEST_SCHEMA_VERSION 字面值；
    // - 库的版本：用 MaiBot 自己 .venv 里的 Python 读各库文件。库是 WAL 模式，新写的版本号可能还在 -wal 里，
    //   直接读文件头不可靠。先只读打开（MaiBot 运行中也不干扰它），打不开（例如缺 -shm）再普通打开读一次。
    // 任一边读不到（上游改了写法、还没装依赖、还没有数据库）就留空，不拦，照旧更新。
    private fun schemaVersionScript(strict: Boolean = false): String {
        val readUserVersionRo =
            "import sqlite3, sys; p = sys.argv[1]; print(sqlite3.connect(f'file:{p}?mode=ro', uri=True).execute('PRAGMA user_version').fetchone()[0])"
        val readUserVersionRw =
            "import sqlite3, sys; p = sys.argv[1]; print(sqlite3.connect(f'file:{p}', uri=True).execute('PRAGMA user_version').fetchone()[0])"
        val unreadable = if (strict) "echo '无法读取数据库版本，取消恢复'; exit 1" else "continue"
        val requireSchema = if (strict) {
            """[ -n "${'$'}target_schema" ] || { echo '无法确认官方版本的数据库兼容性'; exit 1; }"""
        } else ""
        // 兼容纯整数、常量别名（如 LATEST_SCHEMA_VERSION = V55_SCHEMA_VERSION）与类型注解写法，避免漏判降级
        return """
        target_schema="${'$'}(git show "${'$'}remote_ref:$SCHEMA_SOURCE_PATH" 2>/dev/null | awk ${shellQuote(TARGET_SCHEMA_AWK)})"
        database_schema=""
        python=.venv/bin/python
        if [ ! -x "${'$'}python" ]; then
            python="$(cd /tmp && /root/.local/bin/uv python find --offline 3.13 2>/dev/null || true)"
        fi
        if [ -x "${'$'}python" ] || [ "${if (strict) "yes" else "no"}" = yes ]; then
            for db_file in $DATABASE_PATH bots/*/$DATABASE_PATH; do
                [ -f "${'$'}db_file" ] || continue
                $requireSchema
                ver="${'$'}("${'$'}python" -c ${shellQuote(readUserVersionRo)} "${'$'}db_file" 2>/dev/null ||
                    "${'$'}python" -c ${shellQuote(readUserVersionRw)} "${'$'}db_file" 2>/dev/null || true)"
                case "${'$'}ver" in
                    ""|*[!0-9]*) $unreadable ;;
                esac
                if [ -z "${'$'}database_schema" ] || [ "${'$'}ver" -gt "${'$'}database_schema" ]; then
                    database_schema="${'$'}ver"
                fi
            done
        fi
        printf "%s=%s\n" ${MaiBotUpdateReportKeys.TARGET_SCHEMA} "${'$'}target_schema"
        printf "%s=%s\n" ${MaiBotUpdateReportKeys.DATABASE_SCHEMA} "${'$'}database_schema"
        """.trimIndent()
    }

    // 接在 schemaVersionScript 后面：两边都读到且库比目标代码新，就在动源码之前退出（退出码 4），麦麦照旧用现在的代码。
    private fun refuseDatabaseDowngradeScript(): String =
        """
        if [ -n "${'$'}target_schema" ] && [ -n "${'$'}database_schema" ] && [ "${'$'}database_schema" -gt "${'$'}target_schema" ]; then
            printf "[MaiBotUpdate] database schema %s is newer than %s supports (%s); MaiBot cannot downgrade it, keeping the current source\n" "${'$'}database_schema" "${'$'}branch" "${'$'}target_schema"
            exit 4
        fi
        """.trimIndent()

    private fun reportScript(includeLatest: Boolean): String {
        val latestLine = if (includeLatest) {
            "maidroid_report_revision ${MaiBotUpdateReportKeys.LATEST} \"${'$'}remote_ref\""
        } else {
            ""
        }
        return """
        printf "%s=%s\n" ${MaiBotUpdateReportKeys.CURRENT_BRANCH} "${'$'}current_branch"
        printf "%s=%s\n" ${MaiBotUpdateReportKeys.BRANCH} "${'$'}branch"
        maidroid_report_revision ${MaiBotUpdateReportKeys.INSTALLED} HEAD
        $latestLine
        printf "%s=%s\n" ${MaiBotUpdateReportKeys.LOCAL_CHANGES} "${'$'}(git status --porcelain --untracked-files=no $USER_CHANGES_PATHSPEC | wc -l | tr -d ' ')"
        """.trimIndent()
    }
}
