import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * Verifies repository state, runs local build/lint checks, and creates and pushes a release tag.
 */
abstract class ReleaseTask : DefaultTask() {

    @get:Input abstract val appVersionName: Property<String>
    @get:Input abstract val appVersionCode: Property<Int>
    @get:Input abstract val dryRun: Property<Boolean>
    @get:Input abstract val yes: Property<Boolean>
    @get:Input abstract val skipChecks: Property<Boolean>
    @get:Internal abstract val repoDir: DirectoryProperty

    @TaskAction
    fun release() {
        val versionName = appVersionName.get().trim()
        val versionCode = appVersionCode.get()
        if (versionName.isEmpty() || versionName == "unknown") {
            fail("Invalid versionName \"$versionName\" in app/build.gradle.kts.")
        }
        if (versionCode <= 0) {
            fail("Invalid versionCode $versionCode in app/build.gradle.kts.")
        }

        val nextTag = "v$versionName"
        val repoRoot = repoDir.get().asFile

        checkGitState(repoRoot)
        ensureTagDoesNotExist(repoRoot, nextTag)

        val prevTag = getLatestReleaseTag(repoRoot)
        checkVersionCodeIncremented(repoRoot, prevTag, versionCode)

        println()
        println("[release] Latest tag:  ${prevTag ?: "none"}")
        println("[release] Version:     $versionName (versionCode: $versionCode)")
        println("[release] Next tag:    $nextTag")

        if (prevTag != null) {
            val commits = runGit(repoRoot, "log", "$prevTag..HEAD", "--oneline", "--no-decorate")
            if (commits.isEmpty()) {
                println("\n[release] Warning: no new commits since $prevTag.")
            } else {
                println("\n[release] Commits since $prevTag:\n$commits")
            }
        }

        if (!skipChecks.get()) {
            println("\n[release] Running :app:assembleDebug and :app:lint...")
            val isWindows = System.getProperty("os.name").lowercase().contains("win")
            val gradlew = File(repoRoot, if (isWindows) "gradlew.bat" else "gradlew").absolutePath
            runInteractive(repoRoot, listOf(gradlew, ":app:assembleDebug", ":app:lint"))
        } else {
            println("\n[release] Skipping build and lint checks (-PskipChecks).")
        }

        if (dryRun.get()) {
            println("\n[release] Dry run complete. Would create and push $nextTag to $REMOTE.")
            return
        }

        if (!yes.get() && !confirmRelease(nextTag)) {
            println("[release] Aborted.")
            return
        }

        println("\n[release] Creating and pushing $nextTag...")
        runInteractive(repoRoot, listOf("git", "tag", "-a", nextTag, "-m", "Release $versionName"))
        runInteractive(repoRoot, listOf("git", "push", REMOTE, nextTag))

        println("\n[release] Done! Tag $nextTag pushed to $REMOTE.")
        println("[release] Track the build at: $ACTIONS_URL")
    }

    private fun checkGitState(repoRoot: File) {
        val inWorkTree = runCatching {
            runGit(repoRoot, "rev-parse", "--is-inside-work-tree")
        }.getOrNull()
        if (inWorkTree != "true") {
            fail("Current directory is not a git repository.")
        }

        val branch = runGit(repoRoot, "branch", "--show-current")
        if (branch != MAIN_BRANCH) {
            val displayBranch = branch.ifEmpty { "detached HEAD" }
            fail("Releases must be created from \"$MAIN_BRANCH\" (current branch: \"$displayBranch\").")
        }

        val dirtyTracked = runGit(repoRoot, "status", "--porcelain", "--untracked-files=no")
        if (dirtyTracked.isNotEmpty()) {
            fail("Working tree has uncommitted changes. Commit or stash changes first:\n$dirtyTracked")
        }

        val untracked = runGit(repoRoot, "status", "--porcelain")
            .lineSequence()
            .filter { it.startsWith("?? ") }
            .joinToString("\n")
        if (untracked.isNotEmpty()) {
            println("[release] Warning: untracked files present:\n$untracked")
        }

        println("[release] Fetching $REMOTE/$MAIN_BRANCH and tags...")
        runInteractive(repoRoot, listOf("git", "fetch", REMOTE, MAIN_BRANCH, "--tags"))

        val localHead = runGit(repoRoot, "rev-parse", "HEAD")
        val remoteHead = runGit(repoRoot, "rev-parse", "$REMOTE/$MAIN_BRANCH")
        if (localHead != remoteHead) {
            val counts = runGit(repoRoot, "rev-list", "--left-right", "--count", "HEAD...$REMOTE/$MAIN_BRANCH")
                .split(Regex("\\s+"))
            val ahead = counts.getOrNull(0)?.toIntOrNull() ?: 0
            val behind = counts.getOrNull(1)?.toIntOrNull() ?: 0
            when {
                ahead > 0 && behind > 0 -> fail(
                    "Local $MAIN_BRANCH diverged from $REMOTE/$MAIN_BRANCH ($ahead ahead, $behind behind)."
                )
                ahead > 0 -> fail(
                    "Local $MAIN_BRANCH has $ahead unpushed commit(s). Push to $REMOTE before releasing."
                )
                else -> fail(
                    "Local $MAIN_BRANCH is $behind commit(s) behind $REMOTE/$MAIN_BRANCH. Pull latest changes first."
                )
            }
        }
    }

    private fun ensureTagDoesNotExist(repoRoot: File, tagName: String) {
        val localMatch = runGit(repoRoot, "tag", "--list", tagName)
        if (localMatch == tagName) {
            fail("Tag $tagName already exists locally.")
        }

        val remoteMatch = runGit(repoRoot, "ls-remote", "--tags", REMOTE, "refs/tags/$tagName")
        if (remoteMatch.isNotEmpty()) {
            fail("Tag $tagName already exists on $REMOTE.")
        }
    }

    private fun getLatestReleaseTag(repoRoot: File): String? {
        return runGit(repoRoot, "tag", "--list", "v*", "--sort=-creatordate")
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.contains("-dev") }
    }

    private fun checkVersionCodeIncremented(repoRoot: File, prevTag: String?, versionCode: Int) {
        if (prevTag == null) return
        val prevBuildFile = runCatching {
            runGit(repoRoot, "show", "$prevTag:app/build.gradle.kts")
        }.getOrNull() ?: return

        val prevCode = VERSION_CODE_REGEX.find(prevBuildFile)?.groupValues?.get(1)?.toIntOrNull()
        if (prevCode != null && versionCode <= prevCode) {
            fail(
                "versionCode ($versionCode) must be greater than $prevTag's versionCode ($prevCode). " +
                    "Update app/build.gradle.kts first."
            )
        }
    }

    private fun confirmRelease(tagName: String): Boolean {
        // Gradle daemon detaches stdin so interactive prompts only work with --no-daemon
        val console = System.console()
            ?: fail("Interactive confirmation is unavailable under Gradle daemon. Re-run with -Pyes (or --no-daemon) to proceed.")

        val answer = console.readLine("\nCreate and push tag $tagName? [y/N] ")?.trim()?.lowercase() ?: ""
        return answer == "y" || answer == "yes"
    }

    private fun runGit(repoRoot: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git") + args)
            .directory(repoRoot)
            .start()

        // Drain stderr on a separate thread so large git output cannot deadlock pipes
        var stderr = ""
        val stderrThread = Thread {
            stderr = process.errorStream.bufferedReader().use { it.readText() }
        }
        stderrThread.start()
        val stdout = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        stderrThread.join()

        if (exitCode != 0) {
            val details = listOf(stderr.trim(), stdout.trim()).filter { it.isNotEmpty() }.joinToString("\n")
            throw GradleException(
                "[release] Error: git ${args.joinToString(" ")} failed (exit $exitCode)" +
                    if (details.isNotEmpty()) ":\n$details" else "."
            )
        }
        return stdout.trim()
    }

    private fun runInteractive(repoRoot: File, command: List<String>) {
        val exitCode = ProcessBuilder(command)
            .directory(repoRoot)
            .inheritIO()
            .start()
            .waitFor()
        if (exitCode != 0) {
            fail("Command failed with exit code $exitCode: ${command.joinToString(" ")}")
        }
    }

    private fun fail(message: String): Nothing {
        throw GradleException("[release] Error: $message")
    }

    companion object {
        private const val MAIN_BRANCH = "master"
        private const val REMOTE = "origin"
        private const val ACTIONS_URL = "https://github.com/nightwaveplaza/app-android/actions"
        private val VERSION_CODE_REGEX = Regex("""\bversionCode\s*=\s*(\d+)""")
    }
}
