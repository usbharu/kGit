package org.kgit.cli

import org.kgit.VERSION
import org.kgit.cli.host.CliHost
import org.kgit.cli.host.CliOutput
import org.kgit.cli.host.gitConfigHost
import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.diff.DiffService
import org.kgit.core.diff.DiffStatus
import org.kgit.core.diff.UnifiedDiffFormatter
import org.kgit.core.diff.UnifiedDiffOptions
import org.kgit.core.errors.AmbiguousObjectException
import org.kgit.core.errors.CorruptObjectException
import org.kgit.core.errors.CorruptPackException
import org.kgit.core.errors.IdentityException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.errors.UnsupportedPackException
import org.kgit.core.fs.FileStore
import org.kgit.core.fs.RootedFileStore
import org.kgit.core.index.DirCache
import org.kgit.core.index.DirCacheBuilder
import org.kgit.core.index.DirCacheEntry
import org.kgit.core.objects.Commit
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.PersonIdent
import org.kgit.core.objects.Tag
import org.kgit.core.objects.Tree
import org.kgit.core.objects.TreeEntry
import org.kgit.core.objects.TreeFlattener
import org.kgit.core.objects.TreeItem
import org.kgit.core.pack.VerifyPackService
import org.kgit.core.repo.BranchAlreadyExistsException
import org.kgit.core.repo.BranchInUseException
import org.kgit.core.repo.BranchNotMergedException
import org.kgit.core.repo.BranchNotFoundException
import org.kgit.core.repo.BranchService
import org.kgit.core.repo.CommitBuilder
import org.kgit.core.repo.CommitMessage
import org.kgit.core.repo.CommitService
import org.kgit.core.repo.CloneService
import org.kgit.core.repo.CountObjects
import org.kgit.core.repo.DirectRef
import org.kgit.core.repo.FetchOptions
import org.kgit.core.repo.FetchResult
import org.kgit.core.repo.FetchService
import org.kgit.core.repo.FsckOptions
import org.kgit.core.repo.FsckService
import org.kgit.core.repo.GcService
import org.kgit.core.repo.GitConfig
import org.kgit.core.repo.GitConfigEntry
import org.kgit.core.repo.IdentityResolver
import org.kgit.core.repo.IndexCorruptException
import org.kgit.core.repo.MergeConflict
import org.kgit.core.repo.MergeConflictType
import org.kgit.core.repo.MergeLocalChangesException
import org.kgit.core.repo.MergeService
import org.kgit.core.repo.MergeState
import org.kgit.core.repo.MergeStatus
import org.kgit.core.repo.PushOptions
import org.kgit.core.repo.PushService
import org.kgit.core.repo.MergeNotFastForwardException
import org.kgit.core.repo.OctopusMergeConflictException
import org.kgit.core.repo.MergePathConflictException
import org.kgit.core.repo.MergeRefusedException
import org.kgit.core.repo.NothingToCommitException
import org.kgit.core.repo.UnrelatedHistoriesException
import org.kgit.core.repo.Ref
import org.kgit.core.repo.RefChange
import org.kgit.core.repo.RefDatabase
import org.kgit.core.repo.ReflogEntry
import org.kgit.core.repo.ReflogExpiry
import org.kgit.core.repo.ReflogWriter
import org.kgit.core.repo.Repository
import org.kgit.core.repo.ResetMode
import org.kgit.core.repo.ResetNotUpToDateException
import org.kgit.core.repo.ResetService
import org.kgit.core.repo.SymbolicRef
import org.kgit.core.repo.TagAlreadyExistsException
import org.kgit.core.repo.TagNotFoundException
import org.kgit.core.repo.TagService
import org.kgit.core.revwalk.MergeBase
import org.kgit.core.revwalk.RevisionRange
import org.kgit.core.revwalk.RevCommit
import org.kgit.core.revwalk.RevSort
import org.kgit.core.revwalk.RevWalk
import org.kgit.core.storage.ObjectDatabase
import org.kgit.core.storage.ObjectReader
import org.kgit.core.storage.RawObject
import org.kgit.core.util.ByteArrayBuilder
import org.kgit.core.util.GitDate
import org.kgit.core.util.GitPathQuote
import org.kgit.core.util.WildMatch
import org.kgit.core.worktree.CleanOptions
import org.kgit.core.worktree.CleanService
import org.kgit.core.worktree.AddResult
import org.kgit.core.worktree.CheckoutResult
import org.kgit.core.worktree.CheckoutService
import org.kgit.core.worktree.CheckoutUnmergedIndexException
import org.kgit.core.worktree.GitAttributes
import org.kgit.core.worktree.IgnoreRules
import org.kgit.core.worktree.IgnoredFilesMode
import org.kgit.core.worktree.IndexBuilder
import org.kgit.core.worktree.IndexOperations
import org.kgit.core.worktree.Pathspec
import org.kgit.core.worktree.PathspecNotMatchedException
import org.kgit.core.worktree.RemoveRefusedException
import org.kgit.core.worktree.Status
import org.kgit.core.worktree.StatusEntry
import org.kgit.core.worktree.StatusService
import org.kgit.core.worktree.TreeBuilder
import org.kgit.core.worktree.UntrackedFilesMode
import org.kgit.core.worktree.WorkingTree
import org.kgit.core.worktree.WorktreeConflictException
import org.kgit.core.worktree.WorktreeUpdatePolicy
import org.kgit.core.worktree.WorktreeUpdater

/** Version reported by `kgit --version`; mirrors the common [VERSION]. */
const val KGIT_VERSION: String = VERSION

/**
 * Command-line entry point shared by every host.
 *
 * Commands write to the host sinks so tests can exercise them without spawning
 * a process. Blobs are written as raw bytes; text is never used for binary
 * payloads.
 */
object Cli {
    /**
     * Runs [args] against [host], catching expected failures and returning the
     * process exit code. Platform-specific work happens only through [host].
     */
    fun execute(args: List<String>, host: CliHost): Int {
        val out = Output(host.stdout)
        val err = Output(host.stderr)
        return try {
            dispatch(args, host.cwd, out, err, host)
        } catch (failure: CliFailure) {
            val message = failure.message
            if (!message.isNullOrEmpty()) {
                if (failure.prefix.isEmpty()) {
                    err.line(message)
                } else {
                    err.line("${failure.prefix}: $message")
                }
            }
            failure.exitCode
        } catch (exception: RemoveRefusedException) {
            // Report already formatted like Git and exit 1, not the generic 128.
            err.text((exception.message ?: "refusing to remove paths") + "\n")
            1
        } catch (exception: NoSuchObjectException) {
            err.line("fatal: ${exception.message}")
            128
        } catch (exception: NoSuchFileException) {
            err.line("fatal: ${exception.message}")
            128
        } catch (exception: RepositoryNotFoundException) {
            err.line("fatal: ${exception.message}")
            128
        } catch (exception: RefUpdateException) {
            err.line("fatal: ${exception.message}")
            128
        } catch (exception: AmbiguousObjectException) {
            err.line("fatal: ${exception.message}")
            128
        } catch (exception: IdentityException) {
            err.line("fatal: ${exception.message}")
            128
        } catch (exception: IllegalArgumentException) {
            err.line("fatal: ${exception.message ?: "invalid argument"}")
            128
        } catch (exception: IllegalStateException) {
            err.line("fatal: ${exception.message ?: "invalid repository state"}")
            128
        } catch (exception: Exception) {
            err.line("fatal: ${exception.message ?: exception::class.simpleName ?: "error"}")
            128
        } finally {
            try {
                host.stdout.flush()
            } catch (_: Exception) {
                // Nothing useful can be reported if stdout is gone.
            }
            try {
                host.stderr.flush()
            } catch (_: Exception) {
                // Nothing useful can be reported if stderr is gone.
            }
        }
    }

    private fun dispatch(
        args: List<String>,
        initialCwd: String,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var workDir = initialCwd
        var gitDirValue: String? = null
        val optionConfigs = mutableListOf<String>()
        var index = 0

        fun changeDirectory(value: String) {
            if (value.isEmpty()) {
                throw CliFailure("cannot change to '': No such file or directory")
            }
            val resolved = resolvePath(host, workDir, value)
            if (!host.isDirectory(resolved)) {
                val reason = if (host.pathExists(resolved)) {
                    "Not a directory"
                } else {
                    "No such file or directory"
                }
                throw CliFailure("cannot change to '$value': $reason")
            }
            workDir = resolved
        }

        while (index < args.size) {
            val argument = args[index]
            when {
                argument == "-C" -> {
                    val value = args.getOrNull(index + 1)
                        ?: throw CliFailure("option -C requires a path")
                    changeDirectory(value)
                    index += 2
                }
                argument.startsWith("-C") && argument.length > 2 -> {
                    changeDirectory(argument.substring(2))
                    index++
                }
                argument == "--git-dir" -> {
                    gitDirValue = args.getOrNull(index + 1)
                        ?: throw CliFailure("option --git-dir requires a path")
                    index += 2
                }
                argument.startsWith("--git-dir=") -> {
                    gitDirValue = argument.substringAfter('=')
                    index++
                }
                argument == "-c" -> {
                    val value = args.getOrNull(index + 1)
                        ?: throw CliFailure(
                            "-c expects a configuration string\n$TOP_LEVEL_USAGE",
                            exitCode = 129,
                            prefix = "error"
                        )
                    optionConfigs.add(value)
                    index += 2
                }
                argument == "--no-pager" || argument == "-P" -> index++
                argument == "--bare" -> {
                    // Git resolves a bare invocation against the directory
                    // selected by the -C options seen so far.
                    gitDirValue = workDir
                    index++
                }
                argument == "-h" || argument == "--help" -> {
                    out.text(topLevelHelp())
                    return 0
                }
                argument == "-v" || argument == "--version" -> {
                    out.line("kgit version $KGIT_VERSION")
                    return 0
                }
                argument.startsWith("-") ->
                    throw unknownGlobalOption(argument)
                else -> break
            }
        }

        if (index >= args.size) {
            // git with no arguments prints its top-level usage on stdout and
            // exits 1.
            out.text(topLevelHelp())
            return 1
        }

        if (gitDirValue != null && gitDirValue.isEmpty()) {
            val command = args[index]
            throw CliFailure(
                if (command == "init") {
                    "The empty string is not a valid path"
                } else {
                    "not a git repository: ''"
                }
            )
        }
        // Git resolves a relative --git-dir against the directory selected by
        // the last -C, not against the directory where the option appeared.
        val gitDirOption = gitDirValue?.let { resolvePath(host, workDir, it) }
        val command = args[index]
        val rest = args.subList(index + 1, args.size)
        val configOverrides = parseGlobalConfigOverrides(host.env, optionConfigs)
        val effectiveHost = if (configOverrides.isEmpty()) {
            host
        } else {
            ConfigOverrideCliHost(host, configOverrides)
        }
        return try {
            when (command) {
                "init" -> commandInit(rest, workDir, gitDirOption, out, effectiveHost)
                "config" -> commandConfig(rest, workDir, gitDirOption, out, err, effectiveHost)
                "hash-object" -> commandHashObject(rest, workDir, gitDirOption, out, effectiveHost)
                "cat-file" -> commandCatFile(rest, workDir, gitDirOption, out, effectiveHost)
                "ls-tree" -> commandLsTree(rest, workDir, gitDirOption, out, effectiveHost)
                "rev-parse" -> commandRevParse(rest, workDir, gitDirOption, out, err, effectiveHost)
                "update-ref" -> commandUpdateRef(rest, workDir, gitDirOption, out, err, effectiveHost)
                "symbolic-ref" -> commandSymbolicRef(rest, workDir, gitDirOption, out, effectiveHost)
                "show-ref" -> commandShowRef(rest, workDir, gitDirOption, out, err, effectiveHost)
                "add" -> commandAdd(rest, workDir, gitDirOption, out, err, effectiveHost)
                "rm" -> commandRemove(rest, workDir, gitDirOption, out, effectiveHost)
                "ls-files" -> commandLsFiles(rest, workDir, gitDirOption, out, effectiveHost)
                "write-tree" -> commandWriteTree(rest, workDir, gitDirOption, out, effectiveHost)
                "commit-tree" -> commandCommitTree(
                    rest, workDir, gitDirOption, out, effectiveHost
                )
                "commit" -> commandCommit(rest, workDir, gitDirOption, out, err, effectiveHost)
                "log" -> commandLog(rest, workDir, gitDirOption, out, effectiveHost)
                "rev-list" -> commandRevList(rest, workDir, gitDirOption, out, effectiveHost)
                "diff" -> commandDiff(rest, workDir, gitDirOption, out, effectiveHost)
                "show" -> commandShow(rest, workDir, gitDirOption, out, effectiveHost)
                "status" -> commandStatus(rest, workDir, gitDirOption, out, effectiveHost)
                "checkout" -> commandCheckout(rest, workDir, gitDirOption, out, err, effectiveHost)
                "switch" -> commandSwitch(rest, workDir, gitDirOption, out, err, effectiveHost)
                "branch" -> commandBranch(rest, workDir, gitDirOption, out, err, effectiveHost)
                "reset" -> commandReset(rest, workDir, gitDirOption, out, err, effectiveHost)
                "merge" -> commandMerge(rest, workDir, gitDirOption, out, err, effectiveHost)
                "tag" -> commandTag(rest, workDir, gitDirOption, out, err, effectiveHost)
                "gc" -> commandGc(rest, workDir, gitDirOption, err, effectiveHost)
                "count-objects" -> commandCountObjects(rest, workDir, gitDirOption, out, effectiveHost)
                "reflog" -> commandReflog(rest, workDir, gitDirOption, out, err, effectiveHost)
                "remote" -> commandRemote(rest, workDir, gitDirOption, out, err, effectiveHost)
                "for-each-ref" -> commandForEachRef(rest, workDir, gitDirOption, out, effectiveHost)
                "clean" -> commandClean(rest, workDir, gitDirOption, out, err, effectiveHost)
                "describe" -> commandDescribe(rest, workDir, gitDirOption, out, effectiveHost)
                "fsck" -> commandFsck(rest, workDir, gitDirOption, out, err, effectiveHost)
                "push" -> commandPush(rest, workDir, gitDirOption, out, err, effectiveHost)
                "fetch" -> commandFetch(rest, workDir, gitDirOption, out, err, effectiveHost)
                "worktree" -> commandWorktree(rest, workDir, gitDirOption, out, err, effectiveHost)
                "verify-pack" -> commandVerifyPack(
                    rest, workDir, gitDirOption, out, err, effectiveHost
                )
                "clone" -> commandClone(rest, workDir, out, err, effectiveHost)
                "help" -> commandHelp(rest, out, err)
                else -> {
                    err.line("kgit: '$command' is not a kgit command.")
                    1
                }
            }
        } catch (help: HelpRequested) {
            out.text(commandUsage(help.command) + "\n")
            0
        }
    }

    private fun configOverrideFailure(message: String): Nothing =
        throw CliFailure(
            "$message\nfatal: unable to parse command-line config",
            exitCode = 128,
            prefix = "error"
        )

    /**
     * Collects Git's command-scoped configuration from
     * `GIT_CONFIG_COUNT`/`GIT_CONFIG_KEY_*`/`GIT_CONFIG_VALUE_*` and `-c`
     * options, in ascending precedence order.
     */
    private fun parseGlobalConfigOverrides(
        env: Map<String, String>,
        optionConfigs: List<String>
    ): List<Pair<String, String>> {
        val overrides = ArrayList<Pair<String, String>>()
        val rawCount = env["GIT_CONFIG_COUNT"]
        if (rawCount != null) {
            val count = if (rawCount.isEmpty()) {
                0
            } else {
                rawCount.toIntOrNull()
                    ?: configOverrideFailure("bogus count in GIT_CONFIG_COUNT")
            }
            if (count < 0) {
                configOverrideFailure("too many entries in GIT_CONFIG_COUNT")
            }
            for (position in 0 until count) {
                val key = env["GIT_CONFIG_KEY_$position"]
                    ?: configOverrideFailure("missing config key GIT_CONFIG_KEY_$position")
                val value = env["GIT_CONFIG_VALUE_$position"]
                    ?: configOverrideFailure("missing config value GIT_CONFIG_VALUE_$position")
                validateConfigOverride(key, value, overrides)
            }
        }
        for (entry in optionConfigs) {
            val separator = entry.indexOf('=')
            val key = if (separator < 0) entry else entry.substring(0, separator)
            val value = if (separator < 0) "" else entry.substring(separator + 1)
            validateConfigOverride(key, value, overrides)
        }
        return overrides
    }

    private fun validateConfigOverride(
        rawKey: String,
        value: String,
        target: MutableList<Pair<String, String>>
    ) {
        try {
            parseConfigKey(rawKey)
        } catch (failure: CliFailure) {
            configOverrideFailure(failure.message ?: "invalid key: $rawKey")
        }
        target.add(rawKey to value)
    }

    private fun applyCommandLineOverrides(
        repository: Repository,
        overrides: List<Pair<String, String>>
    ) {
        if (overrides.isEmpty()) return
        val commandLine = GitConfig()
        for ((rawKey, value) in overrides) {
            val key = parseConfigKey(rawKey)
            commandLine.addString(key.section, key.subsection, key.key, value)
        }
        val worktreeLayers = if (
            repository.config.getBoolean("extensions", null, "worktreeConfig") == true
        ) {
            listOf(GitConfig.load(repository.gitDir, "config.worktree", missingOk = true))
        } else {
            emptyList()
        }
        repository.config.withOverrides(worktreeLayers + commandLine)
    }

    /**
     * Host wrapper that applies command-line configuration (`-c` and
     * `GIT_CONFIG_COUNT`) to every repository it opens.
     */
    private class ConfigOverrideCliHost(
        private val delegate: CliHost,
        val overrides: List<Pair<String, String>>
    ) : CliHost by delegate {
        override fun openRepository(workDir: String, gitDirOption: String?): Repository =
            delegate.openRepository(workDir, gitDirOption).also {
                applyCommandLineOverrides(it, overrides)
            }

        override fun openRepositoryAt(path: String): Repository =
            delegate.openRepositoryAt(path).also {
                applyCommandLineOverrides(it, overrides)
            }

        override fun initRepository(
            path: String,
            bare: Boolean,
            initialBranch: String
        ): Repository =
            delegate.initRepository(path, bare, initialBranch).also {
                applyCommandLineOverrides(it, overrides)
            }

        override fun initRepository(
            gitDir: String,
            workTree: String?,
            bare: Boolean,
            initialBranch: String
        ): Repository =
            delegate.initRepository(gitDir, workTree, bare, initialBranch).also {
                applyCommandLineOverrides(it, overrides)
            }
    }

    private fun commandHelp(args: List<String>, out: Output, err: Output): Int {
        if (args.isEmpty() || args.all { it == "-h" || it == "--help" }) {
            out.text(topLevelHelp())
            return 0
        }
        if (args.size != 1) return usageFailure("help", exitCode = 129)
        val name = args.single()
        if (name.startsWith("-")) unknownOption("help", name)
        if (name == "help") {
            out.text(HELP_USAGE + "\n")
            return 0
        }
        val spec = COMMANDS[name]
        if (spec == null) {
            err.line("kgit: '$name' is not a kgit command.")
            return 1
        }
        out.text(spec.usage + "\n")
        return 0
    }

    private fun commandInit(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var quiet = false
        var bare = false
        var initialBranch: String? = null
        var directory: String? = null
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            when {
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "--bare" -> bare = true
                argument == "--initial-branch" -> {
                    initialBranch = args.getOrNull(index + 1)
                        ?: throw CliFailure("option --initial-branch requires a value")
                    index++
                }
                argument == "-b" -> {
                    initialBranch = args.getOrNull(index + 1)
                        ?: throw CliFailure("option -b requires a value")
                    index++
                }
                argument.startsWith("--initial-branch=") -> {
                    initialBranch = argument.substringAfter('=')
                }
                argument == "-h" || argument == "--help" -> throw HelpRequested("init")
                argument == "--" -> {
                    index++
                    while (index < args.size) {
                        if (directory != null) throw CliFailure("too many arguments")
                        directory = args[index]
                        index++
                    }
                    break
                }
                argument.startsWith("-") -> unknownOption("init", argument)
                else -> {
                    if (directory != null) throw CliFailure("too many arguments")
                    directory = argument
                }
            }
            index++
        }

        val target = resolvePath(host, workDir, directory ?: ".")
        val previewGitDir = when {
            gitDirOption != null -> gitDirOption
            bare -> target
            else -> resolveDotGit(host, target)
        }
        val existed = looksLikeGitDir(host, previewGitDir)

        val repository = if (gitDirOption != null) {
            host.initRepository(
                gitDir = gitDirOption,
                workTree = if (bare) null else target,
                bare = bare,
                initialBranch = initialBranch ?: DEFAULT_INITIAL_BRANCH
            )
        } else {
            host.initRepository(target, bare, initialBranch ?: DEFAULT_INITIAL_BRANCH)
        }

        if (initialBranch == null && !existed) {
            // Git consults init.defaultBranch from the system/global config for
            // a newly initialized repository. The repository's config exposes
            // those layers as read-only fallbacks, so read it after creation
            // and point the unborn HEAD at the configured branch.
            val configured = repository.config.getString("init", null, "defaultBranch")
            if (configured != null && configured != DEFAULT_INITIAL_BRANCH) {
                val targetRef = "refs/heads/$configured"
                if (!repository.refDatabase.isValidRefName(targetRef)) {
                    throw CliFailure(
                        "invalid branch name: init.defaultBranch = $configured"
                    )
                }
                repository.refDatabase.setHeadSymbolic(targetRef)
            }
        }

        val gitDirPath = host.gitDirPath(repository)
        if (!quiet) {
            val display = displayPath(gitDirPath)
            val prefix = if (existed) "Reinitialized existing" else "Initialized empty"
            out.line("$prefix kGit repository in $display")
        }
        return 0
    }

    private fun commandConfig(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        val subcommand = args.firstOrNull()
        val subcommandAction = when (subcommand) {
            "get" -> ConfigAction.AUTO
            "get-all" -> ConfigAction.GET_ALL
            "get-regexp" -> ConfigAction.GET_REGEXP
            "set" -> ConfigAction.SET
            "unset" -> ConfigAction.UNSET
            "unset-all" -> ConfigAction.UNSET_ALL
            "list" -> ConfigAction.LIST
            "rename-section" -> ConfigAction.RENAME_SECTION
            "remove-section" -> ConfigAction.REMOVE_SECTION
            else -> null
        }
        var action = subcommandAction ?: ConfigAction.AUTO
        var getSubcommandAll = false
        var getSubcommandRegexp = false
        var scope = ConfigScope.ANY
        var fileArgument: String? = null
        var type: ConfigType? = null
        var defaultValue: String? = null
        var nameOnly = false
        var showOrigin = false
        var showScope = false
        var nulTerminated = false
        val positionals = mutableListOf<String>()
        var index = if (subcommandAction != null) 1 else 0
        var endOfOptions = false

        fun usageFailure(message: String): Nothing =
            throw CliFailure(
                message + "\n" + commandUsage("config"),
                exitCode = 129,
                prefix = "error"
            )

        fun requireValue(option: String): String {
            val value = args.getOrNull(index + 1)
                ?: usageFailure("option '$option' requires a value")
            index++
            return value
        }

        fun selectAction(next: ConfigAction) {
            if (action != ConfigAction.AUTO) {
                usageFailure("only one action at a time")
            }
            action = next
        }

        fun selectScope(next: ConfigScope) {
            if (scope != ConfigScope.ANY) {
                usageFailure("only one config file at a time")
            }
            scope = next
        }

        fun selectType(next: ConfigType) {
            if (type != null) usageFailure("only one type at a time")
            type = next
        }

        fun parseTypeName(value: String): ConfigType = when (value) {
            "bool" -> ConfigType.BOOL
            "int" -> ConfigType.INT
            "path" -> ConfigType.PATH
            else -> usageFailure("bad config type '$value'")
        }

        while (index < args.size) {
            val argument = args[index]
            if (endOfOptions) {
                positionals.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> {
                    endOfOptions = true
                    index++
                }
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("config")
                argument == "--all" && subcommand == "get" -> {
                    getSubcommandAll = true
                    index++
                }
                argument == "--all" && subcommand == "unset" -> {
                    action = ConfigAction.UNSET_ALL
                    index++
                }
                argument == "--regexp" && subcommand == "get" -> {
                    getSubcommandRegexp = true
                    index++
                }
                argument == "--get" -> {
                    selectAction(ConfigAction.GET)
                    index++
                }
                argument == "--get-all" -> {
                    selectAction(ConfigAction.GET_ALL)
                    index++
                }
                argument == "--get-regexp" -> {
                    selectAction(ConfigAction.GET_REGEXP)
                    index++
                }
                argument == "--add" -> {
                    selectAction(ConfigAction.ADD)
                    index++
                }
                argument == "--unset" -> {
                    selectAction(ConfigAction.UNSET)
                    index++
                }
                argument == "--unset-all" -> {
                    selectAction(ConfigAction.UNSET_ALL)
                    index++
                }
                argument == "-l" || argument == "--list" -> {
                    selectAction(ConfigAction.LIST)
                    index++
                }
                argument == "--rename-section" -> {
                    selectAction(ConfigAction.RENAME_SECTION)
                    index++
                }
                argument == "--remove-section" -> {
                    selectAction(ConfigAction.REMOVE_SECTION)
                    index++
                }
                argument == "--local" -> {
                    selectScope(ConfigScope.LOCAL)
                    index++
                }
                argument == "--global" -> {
                    selectScope(ConfigScope.GLOBAL)
                    index++
                }
                argument == "--system" -> {
                    selectScope(ConfigScope.SYSTEM)
                    index++
                }
                argument == "--worktree" -> {
                    selectScope(ConfigScope.WORKTREE)
                    index++
                }
                argument == "--file" -> {
                    selectScope(ConfigScope.FILE)
                    fileArgument = requireValue("--file")
                    index++
                }
                argument.startsWith("--file=") -> {
                    selectScope(ConfigScope.FILE)
                    fileArgument = argument.substringAfter('=')
                    index++
                }
                argument == "--bool" -> {
                    selectType(ConfigType.BOOL)
                    index++
                }
                argument == "--int" -> {
                    selectType(ConfigType.INT)
                    index++
                }
                argument == "--path" -> {
                    selectType(ConfigType.PATH)
                    index++
                }
                argument == "--type" -> {
                    selectType(parseTypeName(requireValue("--type")))
                    index++
                }
                argument.startsWith("--type=") -> {
                    selectType(parseTypeName(argument.substringAfter('=')))
                    index++
                }
                argument == "--default" -> {
                    defaultValue = requireValue("--default")
                    index++
                }
                argument.startsWith("--default=") -> {
                    defaultValue = argument.substringAfter('=')
                    index++
                }
                argument == "--name-only" -> {
                    nameOnly = true
                    index++
                }
                argument == "--show-origin" -> {
                    showOrigin = true
                    index++
                }
                argument == "--show-scope" -> {
                    showScope = true
                    index++
                }
                argument == "-z" -> {
                    nulTerminated = true
                    index++
                }
                argument.startsWith("-") -> unknownOption("config", argument)
                else -> {
                    positionals.add(argument)
                    index++
                }
            }
        }

        if (action == ConfigAction.AUTO && subcommand == "get") {
            action = when {
                getSubcommandRegexp -> ConfigAction.GET_REGEXP
                getSubcommandAll -> ConfigAction.GET_ALL
                else -> ConfigAction.GET
            }
        }
        if (action == ConfigAction.AUTO) {
            action = when (positionals.size) {
                1 -> ConfigAction.GET
                2 -> ConfigAction.SET
                else -> usageFailure("wrong number of arguments")
            }
        }

        val expectedArguments = when (action) {
            ConfigAction.LIST -> 0
            ConfigAction.GET, ConfigAction.GET_ALL, ConfigAction.GET_REGEXP,
            ConfigAction.UNSET, ConfigAction.UNSET_ALL, ConfigAction.REMOVE_SECTION -> 1
            ConfigAction.SET, ConfigAction.ADD, ConfigAction.RENAME_SECTION -> 2
            ConfigAction.AUTO -> 0
        }
        if (positionals.size != expectedArguments) {
            usageFailure("wrong number of arguments, should be $expectedArguments")
        }
        if (nameOnly && action != ConfigAction.LIST && action != ConfigAction.GET_REGEXP) {
            usageFailure("--name-only is only applicable to --list or --get-regexp")
        }
        if (defaultValue != null && action != ConfigAction.GET) {
            usageFailure("--default is only applicable to --get")
        }
        if (nulTerminated &&
            action != ConfigAction.LIST && action != ConfigAction.GET &&
            action != ConfigAction.GET_ALL && action != ConfigAction.GET_REGEXP
        ) {
            usageFailure(
                "-z is only applicable to --list, --get, --get-all, or --get-regexp"
            )
        }
        if ((showOrigin || showScope) &&
            action != ConfigAction.LIST && action != ConfigAction.GET &&
            action != ConfigAction.GET_ALL && action != ConfigAction.GET_REGEXP
        ) {
            usageFailure(
                "--show-origin and --show-scope are only applicable to --list and --get"
            )
        }
        if (type != null &&
            action != ConfigAction.LIST && action != ConfigAction.GET &&
            action != ConfigAction.GET_ALL && action != ConfigAction.GET_REGEXP &&
            action != ConfigAction.SET && action != ConfigAction.ADD
        ) {
            usageFailure("--type is only applicable to --list and --get")
        }

        fun typedWriteValue(value: String): String = when (type) {
            null -> value
            ConfigType.BOOL -> try {
                GitConfig.parseBooleanValue(value).toString()
            } catch (_: IllegalArgumentException) {
                throw CliFailure("invalid boolean value '$value'")
            }
            ConfigType.INT -> try {
                GitConfig.parseIntegerValue(value).toString()
            } catch (_: IllegalArgumentException) {
                throw CliFailure("invalid integer value '$value'")
            }
            ConfigType.PATH -> value
        }

        val key = when (action) {
            ConfigAction.GET, ConfigAction.GET_ALL, ConfigAction.SET,
            ConfigAction.ADD, ConfigAction.UNSET, ConfigAction.UNSET_ALL ->
                parseConfigKey(positionals[0])
            else -> null
        }
        val oldSection = when (action) {
            ConfigAction.RENAME_SECTION, ConfigAction.REMOVE_SECTION ->
                parseConfigSection(positionals[0])
            else -> null
        }
        val newSection = if (action == ConfigAction.RENAME_SECTION) {
            parseConfigSection(positionals[1])
        } else {
            null
        }
        val pattern = if (action == ConfigAction.GET_REGEXP) {
            try {
                Regex(positionals[0], RegexOption.IGNORE_CASE)
            } catch (_: IllegalArgumentException) {
                throw CliFailure("invalid config regexp: ${positionals[0]}")
            }
        } else {
            null
        }

        fun homeDirectory(): String? = host.homeDirectory()

        fun makeLayer(scopeLabel: String, display: String, absolute: String): ConfigLayer {
            val parent = host.parentPath(absolute)
                ?: throw CliFailure("unable to resolve config file '$display'")
            val fileName = host.fileName(absolute)
                ?: throw CliFailure("unable to resolve config file '$display'")
            val exists = host.pathExists(absolute) && !host.isDirectory(absolute)
            val store = host.fileStore(parent)
            return ConfigLayer(
                scope = scopeLabel,
                displayPath = display,
                store = store,
                fileName = fileName,
                exists = exists,
                config = if (exists) GitConfig.load(store, fileName) else GitConfig()
            )
        }

        fun globalLayers(): List<ConfigLayer> {
            val explicit = host.env["GIT_CONFIG_GLOBAL"]
            if (explicit != null) {
                if (explicit.isEmpty()) return emptyList()
                val path = host.resolvePath(workDir, explicit)
                return listOf(makeLayer("global", path, path))
            }
            val layers = mutableListOf<ConfigLayer>()
            val xdg = host.xdgConfigHome()
            if (xdg != null) {
                val path = host.resolvePath(xdg, "git/config")
                layers.add(makeLayer("global", path, path))
            }
            homeDirectory()?.let { home ->
                val path = host.resolvePath(home, ".gitconfig")
                layers.add(makeLayer("global", path, path))
            }
            return layers
        }

        fun globalWriteLayer(): ConfigLayer {
            val explicit = host.env["GIT_CONFIG_GLOBAL"]
            if (explicit != null && explicit.isEmpty()) {
                // Git resolves the empty GIT_CONFIG_GLOBAL against the working
                // directory, fails reads as a missing file and fails writes
                // with "Is a directory".
                return ConfigLayer(
                    scope = "global",
                    displayPath = "",
                    store = host.fileStore(workDir),
                    fileName = "config",
                    exists = false,
                    config = GitConfig(),
                    saveFailure = CliFailure(
                        "could not write config file : Is a directory",
                        exitCode = 4,
                        prefix = "error"
                    )
                )
            }
            val path = if (explicit != null) {
                host.resolvePath(workDir, explicit)
            } else {
                val home = homeDirectory() ?: throw CliFailure("\$HOME not set")
                host.resolvePath(home, ".gitconfig")
            }
            return makeLayer("global", path, path)
        }

        fun systemLayer(includeWhenDisabled: Boolean): ConfigLayer? {
            val noSystem = configFlagEnabled(host.env["GIT_CONFIG_NOSYSTEM"])
            // GIT_CONFIG_NOSYSTEM disables the system layer even when
            // GIT_CONFIG_SYSTEM names a file, matching Git and
            // JvmRepository. Only an explicit --system read (includeWhenDisabled)
            // still addresses the configured file.
            if (noSystem && !includeWhenDisabled) return null
            val path = host.systemConfigPath(workDir) ?: return null
            return makeLayer("system", path, path)
        }

        var repositoryResolved = false
        var repository: Repository? = null
        fun findRepository(): Repository? {
            if (!repositoryResolved) {
                repositoryResolved = true
                repository = try {
                    host.openRepository(workDir, gitDirOption)
                } catch (_: RepositoryNotFoundException) {
                    null
                } catch (_: NoSuchFileException) {
                    null
                }
            }
            return repository
        }

        fun localLayer(required: Boolean): ConfigLayer? {
            val repository = findRepository()
            if (repository == null) {
                if (required) {
                    // The task and Git's common CLI wording both use this
                    // message; the explicit --local variant is reported the
                    // same way so scripts can rely on one fatal line.
                    throw CliFailure("not in a git directory")
                }
                return null
            }
            val absolute = host.resolvePath(commonDirPath(host, repository), "config")
            val workTree = host.workTreePath(repository)
            val display = if (workTree == null) {
                absolute
            } else {
                try {
                    host.relativePath(workTree, absolute).replace('\\', '/')
                } catch (_: IllegalArgumentException) {
                    absolute
                }
            }
            return makeLayer("local", display, absolute)
        }

        fun hasLinkedWorktrees(repository: Repository): Boolean {
            val root = worktreesRoot(host, repository)
            return host.isDirectory(root) &&
                host.listDirectory(root).any { host.isDirectory("$root/$it") }
        }

        fun worktreeLayer(
            required: Boolean,
            explicit: Boolean,
            forAnyRead: Boolean = false
        ): ConfigLayer? {
            val repository = findRepository()
            if (repository == null) {
                if (required) throw CliFailure("not in a git directory")
                return null
            }
            val enabled = repository.config.getBoolean(
                "extensions",
                null,
                "worktreeConfig"
            ) == true
            if (!enabled) {
                if (hasLinkedWorktrees(repository)) {
                    if (!required) return null
                    throw CliFailure(
                        "--worktree cannot be used with multiple working trees unless " +
                            "the config\nextension worktreeConfig is enabled. Please read " +
                            "\"CONFIGURATION FILE\"\nsection in \"git help worktree\" " +
                            "for details",
                        exitCode = 128,
                        prefix = "fatal"
                    )
                }
                if (forAnyRead) return null
                return localLayer(required)
            }
            val absolute = host.resolvePath(
                host.gitDirPath(repository),
                "config.worktree"
            )
            val workTree = host.workTreePath(repository)
            val display = if (workTree != null && host.pathStartsWith(absolute, workTree)) {
                try {
                    host.relativePath(workTree, absolute).replace('\\', '/')
                } catch (_: IllegalArgumentException) {
                    absolute
                }
            } else {
                absolute
            }
            return makeLayer(
                if (explicit) "local" else "worktree",
                display,
                absolute
            )
        }

        val fileLayer = if (scope == ConfigScope.FILE) {
            val argument = fileArgument
                ?: usageFailure("option '--file' requires a value")
            val absolute = host.resolvePath(workDir, argument)
            makeLayer("command", argument, absolute)
        } else {
            null
        }

        val commandLineOverrides =
            (host as? ConfigOverrideCliHost)?.overrides.orEmpty()
        val commandLineLayer = if (commandLineOverrides.isEmpty()) {
            null
        } else {
            val commandConfig = GitConfig()
            for ((rawKey, value) in commandLineOverrides) {
                val parsed = parseConfigKey(rawKey)
                commandConfig.addString(
                    parsed.section,
                    parsed.subsection,
                    parsed.key,
                    value
                )
            }
            ConfigLayer(
                scope = "command",
                displayPath = "command line:",
                store = host.fileStore(workDir),
                fileName = "config",
                exists = true,
                config = commandConfig,
                commandLine = true
            )
        }

        val readLayers = when (scope) {
            ConfigScope.FILE -> listOfNotNull(fileLayer)
            ConfigScope.LOCAL -> listOfNotNull(localLayer(required = true))
            ConfigScope.WORKTREE -> listOfNotNull(
                worktreeLayer(required = true, explicit = true)
            )
            ConfigScope.GLOBAL -> globalLayers()
            ConfigScope.SYSTEM -> listOfNotNull(systemLayer(includeWhenDisabled = true))
            ConfigScope.ANY -> {
                val layers = mutableListOf<ConfigLayer>()
                systemLayer(includeWhenDisabled = false)?.let(layers::add)
                layers.addAll(globalLayers())
                localLayer(required = false)?.let(layers::add)
                worktreeLayer(
                    required = false,
                    explicit = false,
                    forAnyRead = true
                )?.let(layers::add)
                commandLineLayer?.let(layers::add)
                layers
            }
        }

        fun writeLayer(): ConfigLayer = when (scope) {
            ConfigScope.FILE -> fileLayer
                ?: throw CliFailure("option '--file' requires a value")
            ConfigScope.GLOBAL -> globalWriteLayer()
            ConfigScope.SYSTEM -> systemLayer(includeWhenDisabled = true)
                ?: throw CliFailure("system configuration is disabled")
            ConfigScope.LOCAL -> localLayer(required = true)
                ?: throw CliFailure("--local can only be used inside a git repository")
            ConfigScope.WORKTREE -> worktreeLayer(required = true, explicit = true)
                ?: throw CliFailure("--worktree can only be used inside a git repository")
            ConfigScope.ANY -> localLayer(required = true)
                ?: throw CliFailure("not in a git directory")
        }

        if (action == ConfigAction.LIST && scope != ConfigScope.ANY &&
            readLayers.none { it.exists }
        ) {
            val display = when (scope) {
                ConfigScope.GLOBAL -> globalWriteLayer().displayPath
                else -> readLayers.firstOrNull()?.displayPath ?: "config"
            }
            throw CliFailure(
                "unable to read config file '$display': No such file or directory"
            )
        }

        fun canonicalKey(section: String, subsection: String?, key: String): String =
            buildString {
                append(section.lowercase())
                if (subsection != null) {
                    append('.')
                    append(subsection)
                }
                append('.')
                append(key.lowercase())
            }

        fun canonicalKey(key: ConfigKey): String =
            canonicalKey(key.section, key.subsection, key.key)

        fun canonicalKey(entry: GitConfigEntry): String =
            canonicalKey(entry.section, entry.subsection, entry.key)

        fun entryMatches(entry: GitConfigEntry, key: ConfigKey): Boolean =
            entry.section.equals(key.section, ignoreCase = true) &&
                entry.subsection == key.subsection &&
                entry.key.equals(key.key, ignoreCase = true)

        fun matchingEntries(layer: ConfigLayer, key: ConfigKey): List<GitConfigEntry> =
            layer.config.listEntries().filter { entryMatches(it, key) }

        fun expandConfigPath(raw: String): String {
            val home = homeDirectory() ?: return raw
            return when {
                raw == "~" -> home
                raw.startsWith("~/") ->
                    host.resolvePath(home, raw.substring(2))
                else -> raw
            }
        }

        fun convertValue(raw: String, type: ConfigType, keyName: String): String = when (type) {
            ConfigType.BOOL -> try {
                GitConfig.parseBooleanValue(raw).toString()
            } catch (_: IllegalArgumentException) {
                throw CliFailure("bad boolean config value '$raw' for '$keyName'")
            }
            ConfigType.INT -> try {
                GitConfig.parseIntegerValue(raw).toString()
            } catch (_: IllegalArgumentException) {
                throw CliFailure("bad numeric config value '$raw' for '$keyName'")
            }
            ConfigType.PATH -> expandConfigPath(raw)
        }

        fun entryValue(entry: GitConfigEntry): String =
            if (entry.hasValue) entry.value else ""

        fun entryLogicalValue(entry: GitConfigEntry): String =
            if (entry.hasValue) entry.value else "true"

        /** Converts one entry's value, keeping `--path` stricter than `--list`. */
        fun convertEntryValue(
            entry: GitConfigEntry,
            conversion: ConfigType,
            keyName: String
        ): String {
            if (conversion == ConfigType.PATH && !entry.hasValue) {
                throw CliFailure("missing value for '$keyName'")
            }
            return convertValue(entryLogicalValue(entry), conversion, keyName)
        }

        /**
         * `git config --list --type=...` is lenient: entries whose value is
         * not convertible are omitted instead of failing the whole list.
         * `--path` additionally reports a bare variable as missing a value.
         */
        fun convertListValue(
            entry: GitConfigEntry,
            keyName: String
        ): String? = when (type) {
            ConfigType.BOOL -> try {
                GitConfig.parseBooleanValue(entryLogicalValue(entry)).toString()
            } catch (_: IllegalArgumentException) {
                null
            }
            ConfigType.INT -> try {
                GitConfig.parseIntegerValue(entryLogicalValue(entry)).toString()
            } catch (_: IllegalArgumentException) {
                null
            }
            ConfigType.PATH -> if (entry.hasValue) {
                expandConfigPath(entry.value)
            } else {
                err.line("error: missing value for '$keyName'")
                null
            }
            null -> entryValue(entry)
        }

        fun originOf(layer: ConfigLayer): String =
            if (layer.commandLine) layer.displayPath else "file:${layer.displayPath}"

        fun writeRecord(scopeLabel: String, origin: String, record: String) {
            if (nulTerminated) {
                if (showScope) {
                    out.bytes(scopeLabel.encodeToByteArray())
                    out.bytes(byteArrayOf(0))
                }
                if (showOrigin) {
                    out.bytes(origin.encodeToByteArray())
                    out.bytes(byteArrayOf(0))
                }
                out.bytes(record.encodeToByteArray())
                out.bytes(byteArrayOf(0))
            } else {
                if (showScope) out.text(scopeLabel + "\t")
                if (showOrigin) out.text(origin + "\t")
                out.line(record)
            }
        }

        fun collectMatches(key: ConfigKey): List<Pair<ConfigLayer, GitConfigEntry>> {
            val result = mutableListOf<Pair<ConfigLayer, GitConfigEntry>>()
            for (layer in readLayers) {
                if (!layer.exists) continue
                for (entry in layer.config.listEntries()) {
                    if (entryMatches(entry, key)) result.add(layer to entry)
                }
            }
            return result
        }

        return when (action) {
            ConfigAction.GET -> {
                val targetKey = key ?: error("missing key")
                val matches = collectMatches(targetKey)
                if (matches.isEmpty()) {
                    val fallback = defaultValue ?: return 1
                    val keyName = canonicalKey(targetKey)
                    val value = if (type == null) {
                        fallback
                    } else {
                        convertValue(fallback, type, keyName)
                    }
                    writeRecord("command", "command line:", value)
                    return 0
                }
                val (layer, entry) = matches.last()
                val keyName = canonicalKey(targetKey)
                val value = if (type == null) {
                    entryValue(entry)
                } else {
                    convertEntryValue(entry, type, keyName)
                }
                writeRecord(layer.scope, originOf(layer), value)
                0
            }

            ConfigAction.GET_ALL -> {
                val targetKey = key ?: error("missing key")
                val matches = collectMatches(targetKey)
                if (matches.isEmpty()) return 1
                val keyName = canonicalKey(targetKey)
                for ((layer, entry) in matches) {
                    val value = if (type == null) {
                        entryValue(entry)
                    } else {
                        convertEntryValue(entry, type, keyName)
                    }
                    writeRecord(layer.scope, originOf(layer), value)
                }
                0
            }

            ConfigAction.GET_REGEXP -> {
                val regex = pattern ?: error("missing pattern")
                if (subcommand == "get") {
                    data class RegexMatch(
                        val layer: ConfigLayer,
                        val keyName: String,
                        val value: String
                    )
                    val matches = ArrayList<RegexMatch>()
                    for (layer in readLayers) {
                        if (!layer.exists) continue
                        for (entry in layer.config.listEntries()) {
                            val keyName = canonicalKey(entry)
                            if (!regex.containsMatchIn(keyName)) continue
                            val value = if (type == null) {
                                entryValue(entry)
                            } else {
                                convertEntryValue(entry, type, keyName)
                            }
                            matches.add(RegexMatch(layer, keyName, value))
                        }
                    }
                    if (matches.isEmpty()) {
                        val fallback = defaultValue ?: return 1
                        val value = if (type == null) {
                            fallback
                        } else {
                            convertValue(fallback, type, positionals[0])
                        }
                        writeRecord("command", "command line:", value)
                        return 0
                    }
                    val selected = if (getSubcommandAll) matches else listOf(matches.last())
                    for (match in selected) {
                        writeRecord(
                            match.layer.scope,
                            originOf(match.layer),
                            match.value
                        )
                    }
                    return 0
                }
                var matched = false
                for (layer in readLayers) {
                    if (!layer.exists) continue
                    for (entry in layer.config.listEntries()) {
                        val keyName = canonicalKey(entry)
                        if (!regex.containsMatchIn(keyName)) continue
                        matched = true
                        val record = if (nameOnly) {
                            keyName
                        } else {
                            val value = if (type == null) {
                                entryValue(entry)
                            } else {
                                convertEntryValue(entry, type, keyName)
                            }
                            when {
                                !entry.hasValue && type == null -> keyName
                                nulTerminated -> "$keyName\n$value"
                                else -> "$keyName $value"
                            }
                        }
                        writeRecord(layer.scope, originOf(layer), record)
                    }
                }
                if (matched) 0 else 1
            }

            ConfigAction.LIST -> {
                for (layer in readLayers) {
                    if (!layer.exists) continue
                    for (entry in layer.config.listEntries()) {
                        val keyName = canonicalKey(entry)
                        if (nameOnly) {
                            writeRecord(layer.scope, originOf(layer), keyName)
                            continue
                        }
                        if (type == null) {
                            val record = if (!entry.hasValue) {
                                keyName
                            } else if (nulTerminated) {
                                "$keyName\n${entry.value}"
                            } else {
                                "$keyName=${entry.value}"
                            }
                            writeRecord(layer.scope, originOf(layer), record)
                            continue
                        }
                        val value = convertListValue(entry, keyName) ?: continue
                        val record = if (nulTerminated) {
                            "$keyName\n$value"
                        } else {
                            "$keyName=$value"
                        }
                        writeRecord(layer.scope, originOf(layer), record)
                    }
                }
                0
            }

            ConfigAction.SET -> {
                val layer = writeLayer()
                val targetKey = key ?: error("missing key")
                val keyName = canonicalKey(targetKey)
                val existing = matchingEntries(layer, targetKey)
                if (existing.size > 1) {
                    err.line("warning: $keyName has multiple values")
                    err.line("error: cannot overwrite multiple values with a single value")
                    err.line("       Use a regexp, --add or --replace-all to change $keyName.")
                    return 128
                }
                layer.config.setString(
                    targetKey.section,
                    targetKey.subsection,
                    targetKey.key,
                    typedWriteValue(positionals[1])
                )
                layer.save()
                0
            }

            ConfigAction.ADD -> {
                val layer = writeLayer()
                val targetKey = key ?: error("missing key")
                layer.config.addString(
                    targetKey.section,
                    targetKey.subsection,
                    targetKey.key,
                    typedWriteValue(positionals[1])
                )
                layer.save()
                0
            }

            ConfigAction.UNSET -> {
                val layer = writeLayer()
                val targetKey = key ?: error("missing key")
                val keyName = canonicalKey(targetKey)
                val existing = matchingEntries(layer, targetKey)
                if (existing.isEmpty()) return 5
                if (existing.size > 1) {
                    err.line("warning: $keyName has multiple values")
                    return 5
                }
                layer.config.remove(targetKey.section, targetKey.subsection, targetKey.key)
                layer.save()
                0
            }

            ConfigAction.UNSET_ALL -> {
                val layer = writeLayer()
                val targetKey = key ?: error("missing key")
                if (matchingEntries(layer, targetKey).isEmpty()) return 5
                layer.config.remove(targetKey.section, targetKey.subsection, targetKey.key)
                layer.save()
                0
            }

            ConfigAction.RENAME_SECTION -> {
                val layer = writeLayer()
                val old = oldSection ?: error("missing section")
                val new = newSection ?: error("missing section")
                if (!layer.config.renameSection(
                        old.name,
                        old.subsection,
                        new.name,
                        new.subsection
                    )
                ) {
                    throw CliFailure("no such section: ${positionals[0]}")
                }
                layer.save()
                0
            }

            ConfigAction.REMOVE_SECTION -> {
                val layer = writeLayer()
                val old = oldSection ?: error("missing section")
                if (!layer.config.removeSection(old.name, old.subsection)) {
                    throw CliFailure("no such section: ${positionals[0]}")
                }
                layer.save()
                0
            }

            ConfigAction.AUTO -> 0
        }
    }

    private fun parseConfigKey(raw: String): ConfigKey {
        val firstDot = raw.indexOf('.')
        if (firstDot < 0) throw CliFailure("key does not contain a section: $raw")
        val lastDot = raw.lastIndexOf('.')
        if (lastDot == raw.length - 1) {
            throw CliFailure("key does not contain a variable name: $raw")
        }
        val section = raw.substring(0, firstDot)
        val keyName = raw.substring(lastDot + 1)
        val subsection = if (firstDot == lastDot) {
            null
        } else {
            raw.substring(firstDot + 1, lastDot)
        }
        validateConfigSection(section, raw)
        validateConfigKeyName(keyName, raw)
        validateConfigSubsection(subsection, raw)
        return ConfigKey(section, subsection, keyName)
    }

    private fun parseConfigSection(raw: String): ConfigSection {
        val dot = raw.indexOf('.')
        val section = if (dot < 0) raw else raw.substring(0, dot)
        val subsection = if (dot < 0) null else raw.substring(dot + 1)
        validateConfigSection(section, raw)
        validateConfigSubsection(subsection, raw)
        return ConfigSection(section, subsection)
    }

    private fun validateConfigSection(section: String, raw: String) {
        if (section.isEmpty()) throw CliFailure("key does not contain a section: $raw")
        for (character in section) {
            if (!isConfigSectionCharacter(character)) {
                throw CliFailure("invalid key: $raw")
            }
        }
    }

    private fun validateConfigKeyName(key: String, raw: String) {
        if (key.isEmpty() || !isAsciiLetter(key[0])) {
            throw CliFailure("invalid key: $raw")
        }
        for (character in key) {
            if (!(isAsciiLetter(character) || character in '0'..'9' || character == '-')) {
                throw CliFailure("invalid key: $raw")
            }
        }
    }

    private fun validateConfigSubsection(subsection: String?, raw: String) {
        if (subsection == null) return
        for (character in subsection) {
            if (character == '\n' || character == '\r' || character == '\u0000') {
                throw CliFailure("invalid key: $raw")
            }
        }
    }

    private fun isConfigSectionCharacter(character: Char): Boolean =
        isAsciiLetter(character) || character in '0'..'9' || character == '-'

    private fun isAsciiLetter(character: Char): Boolean =
        character in 'a'..'z' || character in 'A'..'Z'

    private fun configFlagEnabled(value: String?): Boolean {
        if (value == null) return false
        return try {
            GitConfig.parseBooleanValue(value)
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun commandHashObject(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var type = ObjectType.BLOB
        var write = false
        var stdinMode = false
        var stdinPaths = false
        var literally = false
        var filters = true
        var filterPath: String? = null
        var afterTerminator = false
        val files = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                files.add(argument)
            } else {
                when {
                    argument == "--" -> afterTerminator = true
                    argument == "-w" -> write = true
                    argument == "--stdin" -> {
                        if (stdinMode) {
                            hashObjectUsageError("Multiple --stdin arguments are not supported")
                        }
                        stdinMode = true
                    }
                    argument == "--no-stdin" -> stdinMode = false
                    argument == "--stdin-paths" -> stdinPaths = true
                    argument == "--no-stdin-paths" -> stdinPaths = false
                    argument == "--filters" -> filters = true
                    argument == "--no-filters" -> filters = false
                    argument == "--literally" -> literally = true
                    argument == "--no-literally" -> literally = false
                    argument == "--path" || argument == "--no-path" -> {
                        if (argument == "--no-path") {
                            filterPath = null
                        } else {
                            filterPath = args.getOrNull(index + 1)
                                ?: hashObjectUsageError("option `path' requires a value")
                            index++
                        }
                    }
                    argument.startsWith("--path=") ->
                        filterPath = argument.substringAfter('=')
                    argument == "-t" || argument == "--type" -> {
                        val value = args.getOrNull(index + 1)
                            ?: throw CliFailure("option $argument requires a type")
                        type = parseObjectType(value)
                        index++
                    }
                    argument.startsWith("--type=") ->
                        type = parseObjectType(argument.substringAfter('='))
                    argument.startsWith("-t") && argument.length > 2 ->
                        type = parseObjectType(argument.substring(2))
                    argument == "-h" || argument == "--help" ->
                        throw HelpRequested("hash-object")
                    argument.startsWith("-") -> unknownOption("hash-object", argument)
                    else -> files.add(argument)
                }
            }
            index++
        }

        // Validation order mirrors Git's builtin/hash-object.c.
        if (stdinPaths && stdinMode) {
            hashObjectUsageError("Can't use --stdin-paths with --stdin")
        }
        if (stdinPaths && files.isNotEmpty()) {
            hashObjectUsageError("Can't specify files with --stdin-paths")
        }
        if (stdinPaths && filterPath != null) {
            hashObjectUsageError("Can't use --stdin-paths with --path")
        }
        if (!filters && filterPath != null) {
            hashObjectUsageError("Can't use --path with --no-filters")
        }
        // Like Git, doing nothing is a successful no-op: stdin is only read when
        // --stdin or --stdin-paths is given explicitly.
        if (!stdinMode && !stdinPaths && files.isEmpty()) return 0

        // Filters need the repository's attributes and config even without -w;
        // outside a repository Git has nothing to consult either.
        val repository = try {
            openRepository(host, workDir, gitDirOption)
        } catch (notFound: RepositoryNotFoundException) {
            if (write) throw notFound
            null
        }
        val attributes = if (filters && repository != null) {
            // A bare repository has no working tree. Git still applies
            // core.autocrlf from its config, which only needs the config, so
            // use the git directory as the (attribute-less) store.
            val store = repository.workTree ?: repository.gitDir
            GitAttributes(
                store,
                repository.config,
                repository.isWindows,
                gitDir = repository.gitDir
            )
        } else {
            null
        }

        fun relativeToWorkTree(absolute: String): String {
            val repo = repository ?: return absolute.replace('\\', '/')
            val workTreePath = host.workTreePath(repo) ?: return absolute.replace('\\', '/')
            if (!host.pathStartsWith(absolute, workTreePath)) {
                return absolute.replace('\\', '/')
            }
            return host.relativePath(workTreePath, absolute).replace('\\', '/')
        }

        // --path names the path the content should be treated as coming from.
        val explicitFilterPath: String? = filterPath?.let {
            relativeToWorkTree(resolvePath(host, workDir, it))
        }

        fun process(data: ByteArray, attributePath: String?) {
            val payload = if (attributePath == null || attributes == null ||
                type != ObjectType.BLOB
            ) {
                data
            } else {
                attributes.clean(attributePath, data)
            }
            if (!literally && type != ObjectType.BLOB) {
                try {
                    GitObjectCodec.decode(type, payload)
                } catch (_: Exception) {
                    throw CliFailure("refusing to create malformed object")
                }
            }
            val id = if (write) {
                repository!!.objectDatabase.insert(type, payload)
            } else {
                GitObjectCodec.hashObject(type, payload)
            }
            out.line(id.name())
        }

        fun readInput(name: String, attributePath: String?) {
            val path = resolvePath(host, workDir, name)
            if (!host.isRegularFile(path)) {
                throw CliFailure("could not open '$name' for reading")
            }
            process(host.readFile(path), attributePath)
        }

        // Git processes stdin first, then the file arguments one at a time so a
        // failure still leaves earlier -w writes in place.
        if (stdinMode) {
            // Unlike file arguments, stdin has no path unless --path is given;
            // without one Git does not apply filters.
            process(host.readStdin(), explicitFilterPath)
        }
        if (stdinPaths) {
            for (name in stdinPathLines(host.readStdin())) {
                readInput(name, relativeToWorkTree(resolvePath(host, workDir, name)))
            }
        }
        for (name in files) {
            val absolute = resolvePath(host, workDir, name)
            readInput(name, explicitFilterPath ?: relativeToWorkTree(absolute))
        }
        return 0
    }

    private fun hashObjectUsageError(message: String): Nothing =
        throw CliFailure(
            "$message\n${commandUsage("hash-object")}",
            exitCode = 129,
            prefix = "error"
        )

    /**
     * Splits `--stdin-paths` input into one path per line. Git strips the LF
     * and an optional CR, keeps blank lines (which fail as empty paths), and
     * does not add a final empty path when the input ends with a newline.
     */
    private fun stdinPathLines(data: ByteArray): List<String> {
        val text = data.decodeToString()
        val lines = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            val newline = text.indexOf('\n', start)
            val end = if (newline < 0) text.length else newline
            var line = text.substring(start, end)
            if (line.endsWith('\r')) line = line.dropLast(1)
            lines.add(line)
            start = if (newline < 0) text.length else newline + 1
        }
        return lines
    }

    private enum class CatFileBatchMode { BATCH, CHECK, COMMAND }

    private enum class CatFileFormatAtom {
        OBJECT_NAME,
        OBJECT_TYPE,
        OBJECT_SIZE,
        OBJECT_SIZE_DISK,
        DELTA_BASE,
        REST
    }

    private sealed class CatFileFormatPart {
        class Literal(val text: String) : CatFileFormatPart()

        class Atom(val atom: CatFileFormatAtom) : CatFileFormatPart()
    }

    /**
     * A parsed `--batch[-check|-command]=<format>` template.
     *
     * Literal text and the supported atoms are kept separately so output can be
     * written as bytes; [CatFileFormatAtom.REST] carries the raw remainder of
     * the input record without a UTF-8 round trip.
     */
    private class CatFileFormat(
        private val parts: List<CatFileFormatPart>,
        val hasRest: Boolean,
        val needsTypeAndSize: Boolean,
        val needsStorage: Boolean
    ) {
        fun write(out: Output, objectInfo: CatFileBatchObject, rest: ByteArray) {
            for (part in parts) {
                when (part) {
                    is CatFileFormatPart.Literal -> out.text(part.text)
                    is CatFileFormatPart.Atom -> when (part.atom) {
                        CatFileFormatAtom.OBJECT_NAME -> out.text(objectInfo.id.name())
                        CatFileFormatAtom.OBJECT_TYPE -> out.text(objectInfo.type)
                        CatFileFormatAtom.OBJECT_SIZE -> out.text(objectInfo.size.toString())
                        CatFileFormatAtom.OBJECT_SIZE_DISK ->
                            out.text(objectInfo.diskSize.toString())
                        CatFileFormatAtom.DELTA_BASE ->
                            out.text((objectInfo.deltaBase ?: ObjectId.ZERO).name())
                        CatFileFormatAtom.REST -> out.bytes(rest)
                    }
                }
            }
        }

        companion object {
            fun parse(text: String): CatFileFormat {
                val parts = mutableListOf<CatFileFormatPart>()
                val literal = StringBuilder()
                var hasRest = false
                var needsTypeAndSize = false
                var needsStorage = false

                fun flushLiteral() {
                    if (literal.isEmpty()) return
                    parts.add(CatFileFormatPart.Literal(literal.toString()))
                    literal.clear()
                }

                var index = 0
                while (index < text.length) {
                    val character = text[index]
                    if (character != '%' || index + 1 >= text.length) {
                        literal.append(character)
                        index++
                        continue
                    }
                    when (text[index + 1]) {
                        '%' -> {
                            literal.append('%')
                            index += 2
                        }
                        '(' -> {
                            val close = text.indexOf(')', index + 2)
                            if (close < 0) {
                                val element = text.substring(index + 1)
                                throw CliFailure(
                                    "bad cat-file format: element '$element' does not end in ')'"
                                )
                            }
                            val name = text.substring(index + 2, close)
                            val atom = when (name) {
                                "objectname" -> CatFileFormatAtom.OBJECT_NAME
                                "objecttype" -> CatFileFormatAtom.OBJECT_TYPE
                                "objectsize" -> CatFileFormatAtom.OBJECT_SIZE
                                "objectsize:disk" -> CatFileFormatAtom.OBJECT_SIZE_DISK
                                "deltabase" -> CatFileFormatAtom.DELTA_BASE
                                "rest" -> CatFileFormatAtom.REST
                                else -> throw CliFailure(
                                    "bad cat-file format: ${text.substring(index, close + 1)}"
                                )
                            }
                            flushLiteral()
                            parts.add(CatFileFormatPart.Atom(atom))
                            when (atom) {
                                CatFileFormatAtom.OBJECT_TYPE,
                                CatFileFormatAtom.OBJECT_SIZE -> needsTypeAndSize = true
                                CatFileFormatAtom.OBJECT_SIZE_DISK,
                                CatFileFormatAtom.DELTA_BASE -> needsStorage = true
                                CatFileFormatAtom.REST -> hasRest = true
                                CatFileFormatAtom.OBJECT_NAME -> Unit
                            }
                            index = close + 1
                        }
                        else -> {
                            literal.append(character)
                            index++
                        }
                    }
                }
                flushLiteral()
                return CatFileFormat(parts, hasRest, needsTypeAndSize, needsStorage)
            }
        }
    }

    private class CatFileBatchObject(
        val id: ObjectId,
        val type: String,
        val size: Long,
        val data: ByteArray?,
        val diskSize: Long,
        val deltaBase: ObjectId?
    )

    private data class CatFileBatchOptions(
        val mode: CatFileBatchMode,
        val format: CatFileFormat,
        val nulTerminated: Boolean,
        val buffer: Boolean,
        val allObjects: Boolean
    )

    private fun commandCatFile(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var mode: Char? = null
        val positional = mutableListOf<String>()
        var batchMode: CatFileBatchMode? = null
        var batchFormat: String? = null
        var batchAllObjects = false
        var nulTerminated = false
        var buffer = false
        var bufferSpecified = false
        var afterTerminator = false

        fun selectBatch(selected: CatFileBatchMode, format: String?) {
            if (batchMode != null) {
                throw CliFailure(
                    "only one batch option may be specified",
                    exitCode = 129,
                    prefix = "error"
                )
            }
            batchMode = selected
            batchFormat = format
        }

        for (argument in args) {
            if (afterTerminator) {
                positional.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-t" || argument == "-s" || argument == "-p" || argument == "-e" -> {
                    val requested = argument[1]
                    val previous = mode
                    if (previous != null && previous != requested) {
                        throw CliFailure(
                            "options '-$requested' and '-$previous' cannot be used together",
                            exitCode = 129,
                            prefix = "error"
                        )
                    }
                    mode = requested
                }
                argument == "--batch" -> selectBatch(CatFileBatchMode.BATCH, null)
                argument.startsWith("--batch=") ->
                    selectBatch(CatFileBatchMode.BATCH, argument.substringAfter('='))
                argument == "--batch-check" -> selectBatch(CatFileBatchMode.CHECK, null)
                argument.startsWith("--batch-check=") ->
                    selectBatch(CatFileBatchMode.CHECK, argument.substringAfter('='))
                argument == "--batch-command" -> selectBatch(CatFileBatchMode.COMMAND, null)
                argument.startsWith("--batch-command=") ->
                    selectBatch(CatFileBatchMode.COMMAND, argument.substringAfter('='))
                argument == "--batch-all-objects" -> batchAllObjects = true
                argument == "-Z" -> nulTerminated = true
                argument == "--buffer" -> {
                    buffer = true
                    bufferSpecified = true
                }
                argument == "--no-buffer" -> {
                    buffer = false
                    bufferSpecified = true
                }
                argument == "--unordered" || argument == "--no-unordered" ||
                    argument == "--follow-symlinks" || argument == "--no-follow-symlinks" ||
                    argument == "--textconv" || argument == "--no-textconv" ||
                    argument == "--filters" || argument == "--no-filters" ||
                    argument == "--path" || argument.startsWith("--path=") -> throw CliFailure(
                    "cat-file: $argument is not supported",
                    exitCode = 129,
                    prefix = "error"
                )
                argument == "-h" || argument == "--help" -> throw HelpRequested("cat-file")
                argument.startsWith("-") && argument.length > 1 ->
                    unknownOption("cat-file", argument)
                else -> positional.add(argument)
            }
        }

        val selectedBatch = batchMode
        if (selectedBatch != null) {
            if (mode != null) {
                throw CliFailure(
                    "'-$mode' is incompatible with batch mode\n${commandUsage("cat-file")}",
                    exitCode = 129
                )
            }
            if (positional.isNotEmpty()) {
                throw CliFailure(
                    "batch modes take no arguments\n${commandUsage("cat-file")}",
                    exitCode = 129
                )
            }
            val format = CatFileFormat.parse(
                batchFormat ?: CAT_FILE_DEFAULT_BATCH_FORMAT
            )
            val repository = openRepository(host, workDir, gitDirOption)
            return runCatFileBatch(
                CatFileBatchOptions(
                    mode = selectedBatch,
                    format = format,
                    nulTerminated = nulTerminated,
                    buffer = buffer,
                    allObjects = batchAllObjects
                ),
                repository,
                out,
                host
            )
        }

        if (batchAllObjects) {
            throw CliFailure(
                "'--batch-all-objects' requires a batch mode\n${commandUsage("cat-file")}",
                exitCode = 129
            )
        }
        if (nulTerminated) {
            throw CliFailure(
                "'-Z' requires a batch mode\n${commandUsage("cat-file")}",
                exitCode = 129
            )
        }
        if (bufferSpecified) {
            throw CliFailure(
                "'--buffer' requires a batch mode\n${commandUsage("cat-file")}",
                exitCode = 129
            )
        }

        val selectedMode = mode
        if (selectedMode != null) {
            val spec = positional.singleOrNull() ?: run {
                if (positional.size > 1) {
                    throw CliFailure(
                        "too many arguments\n" + commandUsage("cat-file"),
                        exitCode = 129
                    )
                }
                usageFailure("cat-file", exitCode = 129)
            }
            return runCatFileSingleMode(
                selectedMode,
                spec,
                workDir,
                gitDirOption,
                out,
                host
            )
        }

        if (positional.isEmpty()) usageFailure("cat-file", exitCode = 129)
        if (positional.size == 1) usageFailure("cat-file", exitCode = 129)
        if (positional.size > 2) {
            throw CliFailure(
                "too many arguments\n" + commandUsage("cat-file"),
                exitCode = 129
            )
        }
        val typeName = positional[0]
        val expectedType = try {
            ObjectType.fromString(typeName)
        } catch (_: IllegalArgumentException) {
            throw CliFailure("invalid object type \"$typeName\"")
        }
        val spec = positional[1]
        val repository = openRepository(host, workDir, gitDirOption)
        val raw = repository.objectDatabase.readRaw(
            RevisionParser(repository).resolve(spec)
        )
        if (raw.type != expectedType) {
            throw CliFailure("git cat-file $spec: bad file")
        }
        out.bytes(raw.data)
        return 0
    }

    private fun runCatFileSingleMode(
        mode: Char,
        spec: String,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        val repository = openRepository(host, workDir, gitDirOption)
        val id = RevisionParser(repository).resolve(spec)

        if (mode == 'e') {
            return try {
                repository.objectDatabase.readRaw(id)
                0
            } catch (_: NoSuchObjectException) {
                1
            }
        }

        val raw = repository.objectDatabase.readRaw(id)
        when (mode) {
            't' -> out.line(raw.type.label)
            's' -> out.line(raw.data.size.toString())
            'p' -> when (raw.type) {
                ObjectType.BLOB -> out.bytes(raw.data)
                ObjectType.TREE -> {
                    val tree = Tree.parse(raw.data)
                    val quotePaths = repository.config.getBoolean("core", null, "quotepath") ?: true
                    for (entry in tree.entries) {
                        val type = when {
                            entry.mode.isTree -> "tree"
                            entry.mode.isGitlink -> "commit"
                            else -> "blob"
                        }
                        val modeText = entry.mode.toString().padStart(6, '0')
                        out.text("$modeText $type ${entry.id.name()}\t")
                        out.bytes(quotePathBytes(entry.nameBytes, quotePaths))
                        out.line()
                    }
                }
                ObjectType.COMMIT, ObjectType.TAG -> out.bytes(raw.data)
            }
            else -> throw CliFailure("unknown cat-file mode: -$mode")
        }
        return 0
    }

    private fun runCatFileBatch(
        options: CatFileBatchOptions,
        repository: Repository,
        out: Output,
        host: CliHost
    ): Int {
        val parser = RevisionParser(repository)
        val objects = repository.objectDatabase
        val terminator = if (options.nulTerminated) 0.toByte() else '\n'.code.toByte()

        fun writeTerminator() {
            out.bytes(byteArrayOf(terminator))
        }

        fun writeMissing(input: ByteArray) {
            out.bytes(input)
            out.text(" missing")
            writeTerminator()
        }

        fun writeObject(objectInfo: CatFileBatchObject, rest: ByteArray, contents: Boolean) {
            options.format.write(out, objectInfo, rest)
            writeTerminator()
            if (contents) {
                out.bytes(objectInfo.data ?: objects.readRaw(objectInfo.id).data)
                if (options.nulTerminated) writeTerminator() else out.line()
            }
        }

        fun processName(name: ByteArray, rest: ByteArray, contents: Boolean) {
            val resolved = catFileMissingAsNull {
                catFileBatchObject(
                    parser = parser,
                    objects = objects,
                    name = name.decodeToString(),
                    format = options.format,
                    includeContents = contents
                )
            }
            if (resolved == null) {
                writeMissing(name)
            } else {
                writeObject(resolved, rest, contents)
            }
            if (!options.buffer) out.flush()
        }

        fun processCommand(record: ByteArray) {
            if (record.contentEquals(CAT_FILE_FLUSH_COMMAND)) {
                if (!options.buffer) throw CliFailure("flush is only for --buffer mode")
                out.flush()
                return
            }
            if (record.contentEquals(CAT_FILE_INFO_COMMAND)) {
                throw CliFailure("info requires arguments")
            }
            if (record.contentEquals(CAT_FILE_CONTENTS_COMMAND)) {
                throw CliFailure("contents requires arguments")
            }
            if (record.startsWithBytes(CAT_FILE_INFO_PREFIX)) {
                val name = record.copyOfRange(CAT_FILE_INFO_PREFIX.size, record.size)
                if (name.isEmpty()) throw CliFailure("info requires arguments")
                processName(name, EMPTY_BYTES, contents = false)
                return
            }
            if (record.startsWithBytes(CAT_FILE_CONTENTS_PREFIX)) {
                val name = record.copyOfRange(CAT_FILE_CONTENTS_PREFIX.size, record.size)
                if (name.isEmpty()) throw CliFailure("contents requires arguments")
                processName(name, EMPTY_BYTES, contents = true)
                return
            }
            if (record.startsWithBytes(CAT_FILE_FLUSH_PREFIX)) {
                throw CliFailure("flush takes no arguments")
            }
            if (record.isEmpty()) throw CliFailure("empty command in input")
            throw CliFailure("unknown command: '${record.decodeToString()}'")
        }

        if (options.allObjects) {
            val batchContents = options.mode == CatFileBatchMode.BATCH
            for (id in objects.allObjectIds()) {
                val objectInfo = catFileBatchObjectForId(
                    objects = objects,
                    id = id,
                    format = options.format,
                    includeContents = batchContents
                )
                writeObject(objectInfo, EMPTY_BYTES, batchContents)
                if (!options.buffer) out.flush()
            }
            out.flush()
            return 0
        }

        host.readStdinRecords(terminator) { record ->
            val input = stripCatFileCarriageReturn(record, options.nulTerminated)
            when (options.mode) {
                CatFileBatchMode.BATCH, CatFileBatchMode.CHECK -> {
                    val (name, rest) = if (options.format.hasRest) {
                        splitCatFileRest(input)
                    } else {
                        input to EMPTY_BYTES
                    }
                    processName(
                        name = name,
                        rest = rest,
                        contents = options.mode == CatFileBatchMode.BATCH
                    )
                }
                CatFileBatchMode.COMMAND -> processCommand(input)
            }
        }
        out.flush()
        return 0
    }

    private fun catFileBatchObject(
        parser: RevisionParser,
        objects: ObjectDatabase,
        name: String,
        format: CatFileFormat,
        includeContents: Boolean
    ): CatFileBatchObject {
        val id = parser.resolve(name)
        return catFileBatchObjectForId(objects, id, format, includeContents)
    }

    private fun catFileBatchObjectForId(
        objects: ObjectDatabase,
        id: ObjectId,
        format: CatFileFormat,
        includeContents: Boolean
    ): CatFileBatchObject {
        val needsPayload = includeContents || format.needsTypeAndSize
        val raw = if (needsPayload) objects.readRaw(id) else null
        if (raw == null && !objects.has(id)) throw NoSuchObjectException(id)
        val size = raw?.data?.size?.toLong() ?: 0L
        var diskSize = size
        var deltaBase: ObjectId? = null
        if (format.needsStorage) {
            val storage = objects.storageInfo(id) ?: throw NoSuchObjectException(id)
            diskSize = storage.diskSize
            deltaBase = storage.deltaBase
        }
        return CatFileBatchObject(
            id = id,
            type = raw?.type?.label ?: "",
            size = size,
            data = raw?.data,
            diskSize = diskSize,
            deltaBase = deltaBase
        )
    }

    private inline fun <T> catFileMissingAsNull(block: () -> T): T? = try {
        block()
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: AmbiguousObjectException) {
        null
    } catch (_: NoSuchObjectException) {
        null
    } catch (_: CorruptObjectException) {
        null
    } catch (_: CorruptPackException) {
        null
    } catch (_: NoSuchFileException) {
        null
    }

    private fun stripCatFileCarriageReturn(record: ByteArray, nulTerminated: Boolean): ByteArray {
        if (nulTerminated) return record
        if (record.isEmpty() || record[record.size - 1] != '\r'.code.toByte()) return record
        return record.copyOfRange(0, record.size - 1)
    }

    /**
     * Splits `<object> <rest>` the way Git's `%(rest)` does: the first space or
     * tab ends the object name, and the run of spaces/tabs after it is skipped.
     * Subsequent whitespace belongs to the rest unchanged.
     */
    private fun splitCatFileRest(record: ByteArray): Pair<ByteArray, ByteArray> {
        var separator = -1
        for (index in record.indices) {
            if (record[index] == ' '.code.toByte() || record[index] == '\t'.code.toByte()) {
                separator = index
                break
            }
        }
        if (separator < 0) return record to EMPTY_BYTES
        var restStart = separator + 1
        while (
            restStart < record.size &&
            (record[restStart] == ' '.code.toByte() || record[restStart] == '\t'.code.toByte())
        ) {
            restStart++
        }
        return record.copyOfRange(0, separator) to
            record.copyOfRange(restStart, record.size)
    }

    private fun ByteArray.startsWithBytes(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (index in prefix.indices) {
            if (this[index] != prefix[index]) return false
        }
        return true
    }

    private fun commandLsTree(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var recurse = false
        var showTrees = false
        var onlyTrees = false
        var longOutput = false
        var nulTerminated = false
        var nameOnly = false
        var nameStatus = false
        var objectOnly = false
        var fullName = false
        var fullTree = false
        // null disables abbreviation, 0 means the full object id, values 1..40
        // are the requested (not necessarily minimal) length.
        var abbrevLength: Int? = null
        var format: String? = null
        var treeish: String? = null
        val paths = ArrayList<String>()
        var afterTerminator = false
        var index = 0

        fun setShortOption(option: Char) {
            when (option) {
                'd' -> onlyTrees = true
                'r' -> recurse = true
                't' -> showTrees = true
                'l' -> longOutput = true
                'z' -> nulTerminated = true
                'h' -> throw HelpRequested("ls-tree")
                else -> unknownOption("ls-tree", "-$option")
            }
        }

        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                if (treeish == null) treeish = argument else paths.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-h" || argument == "--help" -> throw HelpRequested("ls-tree")
                argument == "-d" -> onlyTrees = true
                argument == "-r" -> recurse = true
                argument == "-t" -> showTrees = true
                argument == "-l" || argument == "--long" -> longOutput = true
                argument == "-z" -> nulTerminated = true
                argument == "--name-only" -> nameOnly = true
                argument == "--name-status" -> nameStatus = true
                argument == "--object-only" -> objectOnly = true
                argument == "--full-name" -> fullName = true
                argument == "--no-full-name" -> fullName = false
                argument == "--full-tree" -> fullTree = true
                argument == "--no-full-tree" -> fullTree = false
                argument == "--abbrev" -> abbrevLength = -1
                argument == "--no-abbrev" -> abbrevLength = null
                argument.startsWith("--abbrev=") -> {
                    val value = argument.substringAfter('=')
                    val parsed = value.toIntOrNull()
                        ?: throw CliFailure(
                            "option `abbrev' expects a numerical value",
                            exitCode = 129,
                            prefix = "error"
                        )
                    abbrevLength = when {
                        parsed == 0 -> 0
                        parsed < 4 -> 4
                        parsed > ObjectId.HEX_CHARS -> ObjectId.HEX_CHARS
                        else -> parsed
                    }
                }
                argument == "--format" -> {
                    format = requiredOptionValue(args, index, "--format")
                    index++
                }
                argument.startsWith("--format=") -> format = argument.substringAfter('=')
                argument.startsWith("--") -> unknownOption("ls-tree", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    for (option in argument.substring(1)) setShortOption(option)
                }
                else -> {
                    if (treeish == null) treeish = argument else paths.add(argument)
                }
            }
            index++
        }

        val formatSpec = format
        val nameOutput = nameOnly || nameStatus
        if (nameOnly && nameStatus) {
            throw CliFailure(
                "options '--name-status' and '--name-only' cannot be used together",
                exitCode = 129,
                prefix = "error"
            )
        }
        if (formatSpec != null) {
            if (longOutput || nameOutput || objectOnly) {
                throw CliFailure(
                    "--format can't be combined with other format-altering options\n\n" +
                        commandUsage("ls-tree"),
                    exitCode = 129
                )
            }
        } else {
            if (longOutput && nameOutput) {
                throw CliFailure(
                    "options '-l' and '--name-only' cannot be used together",
                    exitCode = 129,
                    prefix = "error"
                )
            }
            if (longOutput && objectOnly) {
                throw CliFailure(
                    "options '-l' and '--object-only' cannot be used together",
                    exitCode = 129,
                    prefix = "error"
                )
            }
            if (nameOutput && objectOnly) {
                throw CliFailure(
                    "options '--name-only' and '--object-only' cannot be used together",
                    exitCode = 129,
                    prefix = "error"
                )
            }
        }

        val treeishValue = treeish ?: usageFailure("ls-tree", exitCode = 129)
        val repository = openRepository(host, workDir, gitDirOption)
        val objects = repository.objectDatabase
        val revisionParser = RevisionParser(repository)
        val resolved = try {
            revisionParser.resolve(treeishValue)
        } catch (exception: AmbiguousObjectException) {
            throw exception
        } catch (_: IllegalArgumentException) {
            // Git's ls-tree reports every unresolvable tree-ish this way.
            throw CliFailure("Not a valid object name $treeishValue")
        }
        val peeled = revisionParser.peelTags(resolved)
        val rawRoot = objects.readRaw(peeled)
        val rootTree = when (rawRoot.type) {
            ObjectType.COMMIT -> Commit.parse(rawRoot.data).tree
            ObjectType.TREE -> peeled
            else -> throw CliFailure("not a tree object")
        }

        val prefixText = invocationPrefix(host, workDir, repository).replace('\\', '/')
        val prefixBytes = prefixText.encodeToByteArray()
        val selectors = if (paths.isEmpty()) {
            listOf(
                LsTreeSelector(
                    path = if (fullTree) ByteArray(0) else prefixBytes,
                    directoryOnly = true
                )
            )
        } else {
            paths.map { resolveLsTreeSelector(it, if (fullTree) "" else prefixText) }
        }

        val quotePaths = repository.config.getBoolean("core", null, "quotepath") ?: true
        val records = collectLsTreeRecords(
            reader = objects,
            rootTree = rootTree,
            selectors = selectors,
            recursive = recurse,
            showTrees = showTrees,
            onlyTrees = onlyTrees
        )

        val abbreviation = when (val requested = abbrevLength) {
            null -> null
            -1 -> {
                val configured = repository.config.getString("core", null, "abbrev")
                val number = configured?.takeUnless { it.equals("auto", ignoreCase = true) }
                    ?.toIntOrNull()
                when {
                    number == null -> 7
                    number == 0 -> 0
                    number < 4 -> 4
                    number > ObjectId.HEX_CHARS -> ObjectId.HEX_CHARS
                    else -> number
                }
            }
            else -> requested
        }
        val formatParts = formatSpec?.let(::parseLsTreeFormat)
        // Git special-cases the exact format `%(path)` as an alias for
        // --name-only. Every other custom format quotes the path even with -z.
        val formatPathFastPath = formatParts != null &&
            formatParts.size == 1 &&
            (formatParts.single() as? LsTreeFormatPart.Field)?.name == "path"
        val abbreviationCache = HashMap<ObjectId, String>()
        val fullDisplay = fullName || fullTree

        fun objectName(id: ObjectId): String {
            val length = abbreviation ?: return id.name()
            if (length == 0) return id.name()
            return abbreviationCache.getOrPut(id) {
                var current = length
                val name = id.name()
                while (current < ObjectId.HEX_CHARS) {
                    val prefix = name.substring(0, current)
                    if (objects.resolveAbbrev(prefix).size <= 1) return@getOrPut prefix
                    current++
                }
                name
            }
        }

        for (record in records) {
            val modeText = record.mode.toString().padStart(6, '0')
            val typeText = when {
                record.mode.isTree -> "tree"
                record.mode.isGitlink -> "commit"
                else -> "blob"
            }
            var display = if (fullDisplay) {
                record.pathBytes
            } else {
                displayPathBytes(record.pathBytes, prefixBytes)
            }
            if (!fullDisplay && record.mode.isTree && isNavigationOnlyPath(display)) {
                // A tree entry that is the invocation directory or one of its
                // ancestors is shown with a trailing slash: `.`, `..` and
                // deeper `../..` spellings represent directories, unlike a
                // normal tree entry such as `dir`.
                display = display + '/'.code.toByte()
            }
            val pathBytes = if (nulTerminated &&
                (formatParts == null || formatPathFastPath)
            ) {
                display
            } else {
                quotePathBytes(display, quotePaths)
            }
            var sizeText: String? = null
            fun objectSize(): String {
                sizeText?.let { return it }
                val value = if (record.mode.isBlob) {
                    objects.readRaw(record.id).data.size.toString()
                } else {
                    "-"
                }
                sizeText = value
                return value
            }

            val builder = ByteArrayBuilder(record.pathBytes.size + 96)
            val oidText = objectName(record.id)
            when {
                formatParts != null -> builder.write(
                    renderLsTreeFormat(
                        formatParts,
                        modeText,
                        typeText,
                        oidText,
                        pathBytes,
                        ::objectSize
                    )
                )
                objectOnly -> builder.writeAscii(oidText)
                nameOutput -> builder.write(pathBytes)
                longOutput -> {
                    builder.writeAscii(modeText)
                    builder.writeByte(' '.code)
                    builder.writeAscii(typeText)
                    builder.writeByte(' '.code)
                    builder.writeAscii(oidText)
                    builder.writeByte(' '.code)
                    builder.writeAscii(objectSize().padStart(7, ' '))
                    builder.writeByte('\t'.code)
                    builder.write(pathBytes)
                }
                else -> {
                    builder.writeAscii(modeText)
                    builder.writeByte(' '.code)
                    builder.writeAscii(typeText)
                    builder.writeByte(' '.code)
                    builder.writeAscii(oidText)
                    builder.writeByte('\t'.code)
                    builder.write(pathBytes)
                }
            }
            builder.writeByte(if (nulTerminated) 0 else '\n'.code)
            out.bytes(builder.toByteArray())
        }
        return 0
    }

    private class LsTreeSelector(
        val path: ByteArray,
        val directoryOnly: Boolean
    )

    private data class LsTreeRecord(
        val pathBytes: ByteArray,
        val mode: FileMode,
        val id: ObjectId
    )

    private class LsTreeFrame(
        val treeId: ObjectId,
        val pathPrefix: ByteArray,
        val depth: Int,
        val entries: List<TreeEntry>
    ) {
        var index: Int = 0
    }

    private fun collectLsTreeRecords(
        reader: ObjectReader,
        rootTree: ObjectId,
        selectors: List<LsTreeSelector>,
        recursive: Boolean,
        showTrees: Boolean,
        onlyTrees: Boolean
    ): List<LsTreeRecord> {
        val result = ArrayList<LsTreeRecord>()
        val stack = ArrayList<LsTreeFrame>()
        val active = HashSet<ObjectId>()

        fun pushFrame(treeId: ObjectId, pathPrefix: ByteArray, depth: Int) {
            if (depth > MAX_LS_TREE_DEPTH) {
                throw CorruptObjectException(
                    "tree nesting exceeds the maximum depth of $MAX_LS_TREE_DEPTH " +
                        "at ${treeId.name()}"
                )
            }
            if (!active.add(treeId)) {
                throw CorruptObjectException(
                    "tree cycle detected at ${treeId.name()} " +
                        "(path '${pathPrefix.decodeToString()}')"
                )
            }
            val raw = reader.readRaw(treeId)
            if (raw.type != ObjectType.TREE) {
                throw CorruptObjectException(
                    "object ${treeId.name()} is a ${raw.type.label}, not a tree"
                )
            }
            val tree = try {
                Tree.parse(raw.data)
            } catch (exception: IllegalArgumentException) {
                throw CorruptObjectException(
                    "object ${treeId.name()} has a malformed tree payload: ${exception.message}",
                    exception
                )
            }
            stack.add(LsTreeFrame(treeId, pathPrefix, depth, tree.entries))
        }

        pushFrame(rootTree, ByteArray(0), 0)
        while (stack.isNotEmpty()) {
            val frame = stack[stack.lastIndex]
            if (frame.index >= frame.entries.size) {
                active.remove(frame.treeId)
                stack.removeAt(stack.lastIndex)
                continue
            }
            val entry = frame.entries[frame.index]
            frame.index++
            val path = appendTreePath(frame.pathPrefix, entry.nameBytes)

            if (entry.mode.isTree) {
                val descend = if (recursive) {
                    selectors.any { it.needsRecursiveTraversal(path) }
                } else {
                    selectors.any { it.needsNonRecursiveTraversal(path) }
                }
                val selected = !recursive && selectors.any { it.selects(path) }
                val emit = if (recursive) {
                    descend && (showTrees || onlyTrees)
                } else if (descend) {
                    // A tree traversed to reach a deeper path is printed only
                    // when -t asks for it; otherwise it is not a leaf of the
                    // requested listing.
                    showTrees
                } else {
                    selected
                }
                if (emit) result.add(LsTreeRecord(path, entry.mode, entry.id))
                if (descend) pushFrame(entry.id, path, frame.depth + 1)
            } else {
                val selected = selectors.any { it.selects(path) }
                // Git's -d keeps both trees and gitlink (commit) entries; a
                // submodule is a directory-like entry even though it is not a
                // tree object.
                if (selected && (!onlyTrees || entry.mode.isGitlink)) {
                    result.add(LsTreeRecord(path, entry.mode, entry.id))
                }
            }
        }
        return result
    }

    private fun LsTreeSelector.selects(path: ByteArray): Boolean {
        if (directoryOnly) return isBelowPathBytes(path, this.path)
        return path.contentEquals(this.path) || isBelowPathBytes(path, this.path)
    }

    private fun LsTreeSelector.needsRecursiveTraversal(path: ByteArray): Boolean =
        path.contentEquals(this.path) ||
            isBelowPathBytes(path, this.path) ||
            isBelowPathBytes(this.path, path)

    private fun LsTreeSelector.needsNonRecursiveTraversal(path: ByteArray): Boolean {
        if (isBelowPathBytes(this.path, path)) return true
        return directoryOnly && path.contentEquals(this.path)
    }

    private fun appendTreePath(prefix: ByteArray, name: ByteArray): ByteArray {
        if (prefix.isEmpty()) return name.copyOf()
        val result = ByteArray(prefix.size + 1 + name.size)
        prefix.copyInto(result, 0)
        result[prefix.size] = '/'.code.toByte()
        name.copyInto(result, prefix.size + 1)
        return result
    }

    /** True when every component of [path] is `.` or `..`. */
    private fun isNavigationOnlyPath(path: ByteArray): Boolean {
        if (path.isEmpty()) return false
        var start = 0
        var index = 0
        while (index <= path.size) {
            if (index == path.size || path[index] == '/'.code.toByte()) {
                val length = index - start
                if (length == 0) return false
                val dot = '.'.code.toByte()
                if (length == 1) {
                    if (path[start] != dot) return false
                } else if (length == 2) {
                    if (path[start] != dot || path[start + 1] != dot) return false
                } else {
                    return false
                }
                start = index + 1
            }
            index++
        }
        return true
    }

    /** True when [path] is strictly below [base], comparing whole components. */
    private fun isBelowPathBytes(path: ByteArray, base: ByteArray): Boolean {
        if (path.size <= base.size) return false
        if (!hasBytePrefix(path, base)) return false
        if (base.isEmpty()) return true
        return path[base.size] == '/'.code.toByte()
    }

    /**
     * Resolves one `ls-tree` path argument. Git treats these names as literal
     * paths; `:`-magic that selects the root is accepted, while glob magic is
     * rejected by Git for this command.
     */
    private fun resolveLsTreeSelector(value: String, prefix: String): LsTreeSelector {
        if ('\u0000' in value) throw CliFailure("path must not contain NUL: $value")
        if (value.isEmpty()) {
            throw CliFailure(
                "empty string is not a valid pathspec. " +
                    "please use . instead if you meant to match all paths"
            )
        }
        var text = value
        var rootRelative = false
        when {
            text.startsWith(":/") -> {
                text = text.substring(2)
                rootRelative = true
            }
            text.startsWith(":(top)") -> {
                text = text.substring(":(top)".length)
                rootRelative = true
            }
            text.startsWith(":(literal)") -> {
                text = text.substring(":(literal)".length)
            }
        }
        if (text.startsWith(":(")) {
            val close = text.indexOf(')')
            val magic = if (close > 0) text.substring(2, close) else text
            throw CliFailure(
                "$value: pathspec magic not supported by this command: '$magic'"
            )
        }
        if (text.startsWith("/")) {
            throw CliFailure("$value: '$value' is outside repository")
        }

        val navigationOnly = text.split('/').all {
            it.isEmpty() || it == "." || it == ".."
        }
        val components = ArrayList<String>()
        if (!rootRelative) {
            for (component in prefix.split('/')) {
                if (component.isNotEmpty()) components.add(component)
            }
        }
        for (component in text.split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> {
                    if (components.isEmpty()) {
                        throw CliFailure("$value: '$value' is outside repository")
                    }
                    components.removeAt(components.lastIndex)
                }
                else -> components.add(component)
            }
        }
        val joined = components.joinToString("/")
        return LsTreeSelector(
            path = joined.encodeToByteArray(),
            directoryOnly = text.endsWith("/") || navigationOnly
        )
    }

    private sealed class LsTreeFormatPart {
        class Text(val bytes: ByteArray) : LsTreeFormatPart()
        class Field(val name: String) : LsTreeFormatPart()
    }

    private fun parseLsTreeFormat(format: String): List<LsTreeFormatPart> {
        val parts = ArrayList<LsTreeFormatPart>()
        val literal = StringBuilder()

        fun flushLiteral() {
            if (literal.isNotEmpty()) {
                parts.add(LsTreeFormatPart.Text(literal.toString().encodeToByteArray()))
                literal.clear()
            }
        }

        var index = 0
        while (index < format.length) {
            val character = format[index]
            if (character != '%') {
                literal.append(character)
                index++
                continue
            }
            val next = format.getOrNull(index + 1)
                ?: throw CliFailure("bad ls-tree format: trailing %")
            when (next) {
                '%' -> {
                    literal.append('%')
                    index += 2
                }
                'x' -> {
                    if (index + 3 >= format.length) {
                        throw CliFailure("bad ls-tree format: incomplete %x escape")
                    }
                    val digits = format.substring(index + 2, index + 4)
                    if (digits.any { it !in "0123456789abcdefABCDEF" }) {
                        throw CliFailure("bad ls-tree format: invalid %x escape %x$digits")
                    }
                    flushLiteral()
                    parts.add(
                        LsTreeFormatPart.Text(byteArrayOf(digits.toInt(16).toByte()))
                    )
                    index += 4
                }
                '(' -> {
                    val close = format.indexOf(')', index + 2)
                    if (close < 0) {
                        throw CliFailure("bad ls-tree format: missing ')'")
                    }
                    flushLiteral()
                    parts.add(LsTreeFormatPart.Field(format.substring(index + 2, close)))
                    index = close + 1
                }
                else -> throw CliFailure(
                    "bad ls-tree format: element '$next' does not start with '('"
                )
            }
        }
        flushLiteral()
        for (part in parts) {
            if (part is LsTreeFormatPart.Field && part.name !in LS_TREE_FORMAT_FIELDS) {
                throw CliFailure("bad ls-tree format: %(${part.name})")
            }
        }
        return parts
    }

    private fun renderLsTreeFormat(
        parts: List<LsTreeFormatPart>,
        mode: String,
        type: String,
        objectName: String,
        path: ByteArray,
        objectSize: () -> String
    ): ByteArray {
        val builder = ByteArrayBuilder()
        for (part in parts) {
            when (part) {
                is LsTreeFormatPart.Text -> builder.write(part.bytes)
                is LsTreeFormatPart.Field -> when (part.name) {
                    "objectmode" -> builder.writeAscii(mode)
                    "objecttype" -> builder.writeAscii(type)
                    "objectname" -> builder.writeAscii(objectName)
                    "objectsize" -> builder.writeAscii(objectSize())
                    "objectsize:padded" -> builder.writeAscii(objectSize().padStart(7, ' '))
                    "path" -> builder.write(path)
                }
            }
        }
        return builder.toByteArray()
    }

    private fun commandRevParse(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var verify = false
        var verifyQuiet = false
        var showGitDir = false
        var showTopLevel = false
        var isInsideWorkTree = false
        var showPrefix = false
        var showCdup = false
        var isInsideGitDir = false
        var isBareRepository = false
        var isShallowRepository = false
        var showCommonDir = false
        var showAbsoluteGitDir = false
        var abbrevRef = false
        var shortLength: Int? = null
        val revisions = mutableListOf<String>()
        var afterTerminator = false
        for (argument in args) {
            if (afterTerminator) {
                revisions.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--verify" -> verify = true
                argument == "-q" || argument == "--quiet" -> verifyQuiet = true
                argument == "--short" -> shortLength = 7
                argument.startsWith("--short=") -> {
                    val value = argument.substringAfter('=')
                    shortLength = value.toIntOrNull()
                        ?: throw CliFailure("invalid abbreviation length: $value")
                }
                argument == "--git-dir" -> showGitDir = true
                argument == "--show-toplevel" -> showTopLevel = true
                argument == "--is-inside-work-tree" -> isInsideWorkTree = true
                argument == "--show-prefix" -> showPrefix = true
                argument == "--show-cdup" -> showCdup = true
                argument == "--is-inside-git-dir" -> isInsideGitDir = true
                argument == "--is-bare-repository" -> isBareRepository = true
                argument == "--is-shallow-repository" -> isShallowRepository = true
                argument == "--git-common-dir" -> showCommonDir = true
                argument == "--absolute-git-dir" -> showAbsoluteGitDir = true
                argument == "--abbrev-ref" -> abbrevRef = true
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("rev-parse")
                argument.startsWith("-") -> unknownOption("rev-parse", argument)
                else -> revisions.add(argument)
            }
        }
        // Git clamps --short: values below 4 produce the minimum unique
        // abbreviation (at least 4 hex digits), and values above 40 produce the
        // full object id. `--short=0` and negative values also mean 4.
        if (shortLength != null) {
            shortLength = shortLength.coerceIn(4, ObjectId.HEX_CHARS)
        }
        if (verify && revisions.size != 1) {
            throw CliFailure("--verify requires exactly one revision")
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val gitDirPath = host.gitDirPath(repository)
        val workTreeRoot = host.workTreePath(repository)
        val insideGitDir = host.pathStartsWith(workDir, gitDirPath)
        val insideWorkTree = workTreeRoot != null &&
            host.pathStartsWith(workDir, workTreeRoot) &&
            !insideGitDir

        if (showGitDir) {
            val parent = host.parentPath(gitDirPath)
            val output = when {
                host.isSamePath(workDir, gitDirPath) -> "."
                parent != null &&
                    host.isSamePath(workDir, parent) &&
                    host.fileName(gitDirPath) == ".git" -> ".git"
                else -> gitDirPath
            }
            out.line(output)
        }
        if (showTopLevel) {
            if (workTreeRoot == null || insideGitDir) {
                throw CliFailure("this operation must be run in a work tree")
            }
            out.line(workTreeRoot)
        }
        if (isInsideWorkTree) {
            out.line(if (insideWorkTree) "true" else "false")
        }
        if (showPrefix) {
            val prefix = if (insideWorkTree) {
                host.relativePath(workTreeRoot, workDir)
            } else {
                ""
            }
            out.line(if (prefix.isEmpty()) "" else "$prefix/")
        }
        if (showCdup && insideWorkTree) {
            val prefix = host.relativePath(workTreeRoot, workDir)
            val depth = prefix.split('/').count { it.isNotEmpty() }
            out.line("../".repeat(depth))
        }
        if (isInsideGitDir) {
            out.line(if (insideGitDir) "true" else "false")
        }
        if (isBareRepository) {
            out.line(if (repository.isBare) "true" else "false")
        }
        if (isShallowRepository) {
            out.line(if (repository.shallowCommits.isNotEmpty()) "true" else "false")
        }
        if (showCommonDir) {
            val commonDir = commonDirPath(host, repository)
            val output = when {
                host.isSamePath(workDir, commonDir) -> "."
                insideWorkTree && host.pathStartsWith(commonDir, workTreeRoot) ->
                    host.relativePath(workDir, commonDir)
                else -> commonDir
            }
            out.line(output)
        }
        if (showAbsoluteGitDir) {
            out.line(gitDirPath)
        }

        if (revisions.isEmpty()) {
            return 0
        }

        val parser = RevisionParser(repository)
        val hasRange = revisions.any { isRevisionRange(parser, it) }
        if (verify && (revisions.size != 1 || hasRange)) {
            throw CliFailure("Needed a single revision")
        }
        if (shortLength != null && hasRange && revisions.size == 1) {
            throw CliFailure("Needed a single revision")
        }
        if (shortLength != null && revisions.size > 1 && !hasRange) {
            // Git's --short implies a single-revision request unless a range is
            // part of the argument list.
            throw CliFailure("Needed a single revision")
        }
        for (spec in revisions) {
            if (abbrevRef) {
                if (verify) parser.resolve(spec)
                out.line(parser.abbreviateRefName(spec))
                continue
            }
            if (isRevisionRange(parser, spec)) {
                val range = try {
                    parser.resolveRange(spec)
                } catch (exception: IllegalArgumentException) {
                    throw CliFailure("unknown revision: $spec (${exception.message})")
                }
                val left = range.fromExclusive
                val right = range.toInclusive
                val bases = if (range.symmetric) {
                    try {
                        val leftCommit = parser.peelToCommit(left!!, spec)
                        val rightCommit = parser.peelToCommit(right, spec)
                        MergeBase.findBestInTraversalOrder(
                            repository,
                            leftCommit,
                            rightCommit
                        )
                    } catch (exception: IllegalArgumentException) {
                        throw CliFailure("unknown revision: $spec (${exception.message})")
                    }
                } else {
                    emptyList()
                }
                if (shortLength != null) {
                    out.line(abbreviate(repository, right, shortLength))
                    if (range.symmetric) {
                        left?.let { out.line(abbreviate(repository, it, shortLength)) }
                        for (base in bases) {
                            out.line("^${abbreviate(repository, base, shortLength)}")
                        }
                    } else {
                        left?.let { out.line("^${abbreviate(repository, it, shortLength)}") }
                    }
                } else {
                    out.line(right.name())
                    if (range.symmetric) {
                        left?.let { out.line(it.name()) }
                        for (base in bases) out.line("^${base.name()}")
                    } else {
                        left?.let { out.line("^${it.name()}") }
                    }
                }
                continue
            }
            val id = try {
                parser.resolve(spec)
            } catch (exception: IllegalArgumentException) {
                // `--verify --quiet` is the plumbing idiom for "does this ref
                // exist?" and must fail with exit 1 and no output.
                if (verify && verifyQuiet) return 1
                throw exception
            }
            if (shortLength != null) {
                out.line(abbreviate(repository, id, shortLength))
            } else {
                out.line(id.name())
            }
        }
        return 0
    }

    private sealed class StdinRefOp {
        data class Update(
            val requested: String,
            val refName: String,
            val newValue: String,
            val oldValue: String?,
            val create: Boolean,
            val noDeref: Boolean
        ) : StdinRefOp()

        data class Delete(val refName: String, val oldValue: String?) : StdinRefOp()

        data class Verify(val refName: String, val oldValue: String?) : StdinRefOp()
    }

    private fun commandUpdateRef(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var delete = false
        var noDeref = false
        var stdinMode = false
        var zeroTerminated = false
        var reason: String? = null
        var afterTerminator = false
        val positional = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                positional.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-d" -> delete = true
                argument == "--stdin" -> stdinMode = true
                argument == "-z" -> zeroTerminated = true
                argument == "--no-deref" -> noDeref = true
                argument == "-m" -> {
                    reason = requiredOptionValue(args, index, argument)
                    index++
                }
                argument.startsWith("-m") && argument.length > 2 ->
                    reason = argument.substring(2)
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("update-ref")
                argument.startsWith("-") -> unknownOption("update-ref", argument)
                else -> positional.add(argument)
            }
            index++
        }
        if (zeroTerminated && !stdinMode) {
            return usageFailure("update-ref", exitCode = 129)
        }
        if (stdinMode && (delete || positional.isNotEmpty())) {
            return usageFailure("update-ref", exitCode = 129)
        }
        if (stdinMode) {
            val repository = openRepository(host, workDir, gitDirOption)
            val database = repository.refDatabase
            val parser = RevisionParser(repository)
            val ident = reflogIdentity(host, repository)
            val message = reason.orEmpty()
            val pending = ArrayList<StdinRefOp>()
            var inTransaction = false
            var prepared = false
            var closed = false

            fun checkTransactionState(command: String) {
                if (prepared && command != "commit" && command != "abort") {
                    throw CliFailure("prepared transactions can only be closed")
                }
                if (closed && command != "start" && command != "commit" && command != "abort") {
                    throw CliFailure("transaction is closed")
                }
            }

            fun applyPending(commit: Boolean = true) {
                if (pending.isEmpty()) return
                val changes = ArrayList<RefChange>()
                val reflogEntries = ArrayList<ReflogEntry>()
                val seen = HashSet<String>()
                val deletes = ArrayList<StdinRefOp.Delete>()
                val headTarget = headTargetName(database)
                for (op in pending) {
                    when (op) {
                        is StdinRefOp.Update -> {
                            if (!seen.add(op.refName)) {
                                throw CliFailure(
                                    "multiple updates for ref '${op.refName}' not allowed"
                                )
                            }
                            if (isZeroId(op.newValue)) {
                                if (op.create) {
                                    throw CliFailure(
                                        "create ${op.refName}: zero <new-oid>"
                                    )
                                }
                                deletes.add(StdinRefOp.Delete(op.refName, op.oldValue))
                                continue
                            }
                            val newId = parser.resolve(op.newValue)
                            if (!repository.objectDatabase.has(newId)) {
                                throw CliFailure(
                                    "trying to write ref '${op.refName}' with nonexistent " +
                                        "object ${newId.name()}"
                                )
                            }
                            if ((op.refName == "HEAD" || op.refName.startsWith("refs/heads/")) &&
                                repository.objectDatabase.readRaw(newId).type != ObjectType.COMMIT
                            ) {
                                throw CliFailure(
                                    "trying to write non-commit object ${newId.name()} to " +
                                        "branch '${op.refName}'"
                                )
                            }
                            val expected = if (op.create) {
                                ObjectId.ZERO
                            } else {
                                op.oldValue?.let { resolveExpected(parser, it) }
                            }
                            val oldId = database.resolve(op.refName)
                            changes.add(RefChange.Direct(op.refName, newId, expected))
                            if ((oldId != newId || op.refName == "HEAD") &&
                                reflogEnabled(repository, op.refName) &&
                                (op.refName == "HEAD" || op.refName.startsWith("refs/"))
                            ) {
                                reflogEntries.add(
                                    ReflogEntry(
                                        op.refName,
                                        oldId ?: ObjectId.ZERO,
                                        newId,
                                        ident,
                                        message
                                    )
                                )
                            }
                            // Moving the branch HEAD points at also advances
                            // HEAD's own reflog.
                            if (op.refName == headTarget && op.refName != "HEAD" &&
                                reflogEnabled(repository, "HEAD")
                            ) {
                                val headOld = database.resolve("HEAD") ?: ObjectId.ZERO
                                reflogEntries.add(
                                    ReflogEntry("HEAD", headOld, newId, ident, message)
                                )
                            }
                        }

                        is StdinRefOp.Delete -> {
                            if (!seen.add(op.refName)) {
                                throw CliFailure(
                                    "multiple updates for ref '${op.refName}' not allowed"
                                )
                            }
                            deletes.add(op)
                        }

                        is StdinRefOp.Verify -> {
                            if (!seen.add(op.refName)) {
                                throw CliFailure(
                                    "multiple updates for ref '${op.refName}' not allowed"
                                )
                            }
                            val expected = op.oldValue?.let { resolveExpected(parser, it) }
                                ?: ObjectId.ZERO
                            val current = database.resolve(op.refName)
                            if (current == null) {
                                if (expected != ObjectId.ZERO) {
                                    throw CliFailure(
                                        "cannot lock ref '${op.refName}': unable to resolve " +
                                            "reference '${op.refName}'"
                                    )
                                }
                            } else if (current != expected) {
                                if (expected == ObjectId.ZERO) {
                                    throw CliFailure(
                                        "cannot lock ref '${op.refName}': reference already exists"
                                    )
                                }
                                throw CliFailure(
                                    "cannot lock ref '${op.refName}': is at ${current.name()} " +
                                        "but expected ${expected.name()}"
                                )
                            } else {
                                changes.add(
                                    RefChange.Expect(op.refName, database.get(op.refName))
                                )
                            }
                        }
                    }
                }

                // Verify deletions before touching any ref so a failed
                // expectation leaves earlier updates unapplied, then add them
                // to the same transaction as the updates.
                val deleteChanges = ArrayList<RefChange.Delete>()
                val headDeletes = ArrayList<ObjectId>()
                for (op in deletes) {
                    val expected = op.oldValue?.let { resolveExpected(parser, it) }
                    val current = database.resolve(op.refName)
                    if (expected != null) {
                        if (current != expected) {
                            if (expected == ObjectId.ZERO) {
                                throw CliFailure(
                                    "cannot lock ref '${op.refName}': reference already exists"
                                )
                            }
                            throw CliFailure(
                                "cannot lock ref '${op.refName}': is at " +
                                    "${current?.name() ?: "(missing)"} but expected " +
                                    expected.name()
                            )
                        }
                    }
                    if (op.refName == headTarget && current != null) {
                        headDeletes.add(current)
                    }
                    deleteChanges.add(RefChange.Delete(op.refName, expected))
                }

                if (!commit) return
                val transactionChanges = changes + deleteChanges
                if (transactionChanges.isNotEmpty()) {
                    val transaction = database.beginTransaction(
                        transactionChanges,
                        reflogEntries
                    )
                    for (warning in transaction.publish()) err.line("warning: $warning")
                }
                if (reflogEnabled(repository, "HEAD")) {
                    for (headOld in headDeletes) {
                        ReflogWriter(repository.gitDir, repository.config).append(
                            "HEAD",
                            headOld,
                            ObjectId.ZERO,
                            ident,
                            message
                        )
                    }
                }
                pending.clear()
            }

            if (zeroTerminated) {
                val records = ArrayList<String>()
                host.readStdinRecords(0) { records.add(it.decodeToString()) }
                var recordIndex = 0

                fun nextField(command: String, ref: String, field: String): String {
                    if (recordIndex >= records.size) {
                        throw CliFailure(
                            "$command $ref: unexpected end of input when reading <$field>"
                        )
                    }
                    return records[recordIndex++]
                }

                while (recordIndex < records.size) {
                    val header = records[recordIndex++]
                    if (header.isEmpty()) continue
                    val command = header.substringBefore(' ')
                    val ref = header.substringAfter(' ', "")
                    checkTransactionState(command)
                    when (command) {
                        "option" -> when (ref) {
                            "no-deref" -> noDeref = true
                            else -> throw CliFailure("option: unknown option '$ref'")
                        }
                        "start" -> {
                            if (inTransaction || pending.isNotEmpty()) {
                                throw CliFailure("cannot restart ongoing transaction")
                            }
                            inTransaction = true
                            prepared = false
                            closed = false
                            out.line("start: ok")
                        }
                        "prepare" -> {
                            applyPending(commit = false)
                            prepared = true
                            out.line("prepare: ok")
                        }
                        "commit" -> {
                            applyPending()
                            inTransaction = false
                            prepared = false
                            closed = true
                            out.line("commit: ok")
                        }
                        "abort" -> {
                            pending.clear()
                            inTransaction = false
                            prepared = false
                            closed = true
                            out.line("abort: ok")
                        }
                        "update", "create" -> {
                            if (ref.isEmpty()) throw CliFailure("$command: missing <ref>")
                            val newValue = nextField(command, ref, "new-oid")
                            val oldValue = if (command == "update") {
                                nextField(command, ref, "old-oid").ifEmpty { null }
                            } else {
                                null
                            }
                            val refName =
                                if (noDeref) ref else dereference(database, ref)
                            pending.add(
                                StdinRefOp.Update(
                                    requested = ref,
                                    refName = refName,
                                    newValue = newValue,
                                    oldValue = oldValue,
                                    create = command == "create",
                                    noDeref = noDeref
                                )
                            )
                        }
                        "delete", "verify" -> {
                            if (ref.isEmpty()) throw CliFailure("$command: missing <ref>")
                            val oldValue = nextField(command, ref, "old-oid").ifEmpty { null }
                            val refName =
                                if (noDeref) ref else dereference(database, ref)
                            pending.add(
                                if (command == "delete") {
                                    StdinRefOp.Delete(refName, oldValue)
                                } else {
                                    StdinRefOp.Verify(refName, oldValue)
                                }
                            )
                        }
                        else -> throw CliFailure("unknown command: $command")
                    }
                }
                if (inTransaction || prepared) {
                    pending.clear()
                } else {
                    applyPending()
                }
                return 0
            }
            host.readStdinRecords('\n'.code.toByte()) { record ->
                val line = record.decodeToString().trim()
                if (line.isEmpty()) return@readStdinRecords
                val parts = line.split(Regex("[ \\t]+"))
                val command = parts[0]
                checkTransactionState(command)
                when (command) {
                    "option" -> when (val option = parts.getOrNull(1)) {
                        "no-deref" -> noDeref = true
                        else -> throw CliFailure("option: unknown option '${option ?: ""}'")
                    }
                    "start" -> {
                        if (inTransaction || pending.isNotEmpty()) {
                            throw CliFailure("cannot restart ongoing transaction")
                        }
                        inTransaction = true
                        prepared = false
                        closed = false
                        out.line("start: ok")
                    }
                    "prepare" -> {
                        applyPending(commit = false)
                        prepared = true
                        out.line("prepare: ok")
                    }
                    "commit" -> {
                        applyPending()
                        inTransaction = false
                        prepared = false
                        closed = true
                        out.line("commit: ok")
                    }
                    "abort" -> {
                        pending.clear()
                        inTransaction = false
                        prepared = false
                        closed = true
                        out.line("abort: ok")
                    }
                    "update", "create" -> {
                        val requested = parts.getOrNull(1)
                            ?: throw CliFailure("$command: missing <ref>")
                        val newValue = parts.getOrNull(2)
                            ?: throw CliFailure("$command $requested: missing <new-oid>")
                        val oldValue = if (command == "update") parts.getOrNull(3) else null
                        val maximumParts = if (command == "update") 4 else 3
                        if (parts.size > maximumParts) {
                            throw CliFailure(
                                "$command $requested: invalid <old-oid>: ${parts.last()}"
                            )
                        }
                        val refName = if (noDeref) requested else dereference(database, requested)
                        pending.add(
                            StdinRefOp.Update(
                                requested = requested,
                                refName = refName,
                                newValue = newValue,
                                oldValue = oldValue,
                                create = command == "create",
                                noDeref = noDeref
                            )
                        )
                    }
                    "delete", "verify" -> {
                        val requested = parts.getOrNull(1)
                            ?: throw CliFailure("$command: missing <ref>")
                        if (parts.size > 3) {
                            throw CliFailure(
                                "$command $requested: invalid <old-oid>: ${parts.last()}"
                            )
                        }
                        val refName = if (noDeref) requested else dereference(database, requested)
                        val oldValue = parts.getOrNull(2)
                        pending.add(
                            if (command == "delete") {
                                StdinRefOp.Delete(refName, oldValue)
                            } else {
                                StdinRefOp.Verify(refName, oldValue)
                            }
                        )
                    }
                    else -> throw CliFailure("unknown command: $command")
                }
            }
            if (inTransaction || prepared) {
                pending.clear()
            } else {
                applyPending()
            }
            return 0
        }
        if (positional.isEmpty()) {
            return usageFailure("update-ref", exitCode = 129)
        }
        if (delete && positional.size > 2) throw CliFailure("too many arguments")
        if (!delete && positional.size > 3) throw CliFailure("too many arguments")

        val repository = openRepository(host, workDir, gitDirOption)
        val database = repository.refDatabase
        val requestedName = positional[0]
        // MERGE_HEAD and FETCH_HEAD are read by commit and merge, so accepting a
        // caller-supplied value would let a script fabricate merge state.
        if (requestedName == "MERGE_HEAD" || requestedName == "FETCH_HEAD") {
            if (delete) {
                throw CliFailure(
                    "refusing to update pseudoref '$requestedName'",
                    exitCode = 1,
                    prefix = "error"
                )
            }
            throw CliFailure(
                "update_ref failed for ref '$requestedName': " +
                    "refusing to update pseudoref '$requestedName'"
            )
        }
        val refName = if (noDeref) requestedName else dereference(database, requestedName)
        val parser = RevisionParser(repository)

        if (delete) {
            val expected = positional.getOrNull(1)?.let { resolveExpected(parser, it) }
            deleteRefAndRetireHeadReflog(
                repository,
                database,
                refName,
                expected,
                reflogIdentity(host, repository),
                reason.orEmpty()
            )
            return 0
        }

        val newValue = positional.getOrNull(1)
            ?: throw CliFailure("missing new value for $refName")
        val expected = positional.getOrNull(2)?.let { resolveExpected(parser, it) }

        if (isZeroId(newValue)) {
            deleteRefAndRetireHeadReflog(
                repository,
                database,
                refName,
                expected,
                reflogIdentity(host, repository),
                reason.orEmpty()
            )
            return 0
        }

        val newId = parser.resolve(newValue)
        if (!repository.objectDatabase.has(newId)) {
            throw CliFailure(
                "update_ref failed for ref '$refName': trying to write ref " +
                    "'$refName' with nonexistent object ${newId.name()}"
            )
        }
        // Branches and HEAD may only point at commits. This is a raw object-type
        // check: an annotated tag is rejected rather than silently peeled, so
        // only an explicit `tag^{}` names the commit Git is allowed to write.
        // Other refs, including tags, may point at any existing object.
        val targetId = if (refName == "HEAD" || refName.startsWith("refs/heads/")) {
            if (repository.objectDatabase.readRaw(newId).type != ObjectType.COMMIT) {
                throw CliFailure(
                    "update_ref failed for ref '$refName': trying to write non-commit " +
                        "object ${newId.name()} to branch '$refName'"
                )
            }
            newId
        } else {
            newId
        }

        val oldId = database.resolve(refName)
        val ident = reflogIdentity(host, repository)
        val message = reason.orEmpty()
        val reflogEntries = ArrayList<ReflogEntry>()
        if ((oldId != targetId || refName == "HEAD") &&
            reflogEnabled(repository, refName) &&
            (refName == "HEAD" || refName.startsWith("refs/"))
        ) {
            reflogEntries.add(
                ReflogEntry(refName, oldId ?: ObjectId.ZERO, targetId, ident, message)
            )
        }
        // Moving the branch HEAD points at also advances HEAD's own reflog,
        // whether the caller named HEAD or the branch directly.
        if (refName == headTargetName(database) && refName != "HEAD" &&
            reflogEnabled(repository, "HEAD")
        ) {
            val headOld = database.resolve("HEAD") ?: ObjectId.ZERO
            reflogEntries.add(
                ReflogEntry("HEAD", headOld, targetId, ident, message)
            )
        }

        if (reflogEntries.isEmpty()) {
            if (noDeref) {
                database.writeDirect(refName, targetId, expected)
            } else {
                database.update(refName, targetId, expected)
            }
        } else {
            val transaction = database.beginTransaction(
                changes = listOf(RefChange.Direct(refName, targetId, expected)),
                reflogEntries = reflogEntries
            )
            for (warning in transaction.publish()) err.line("warning: $warning")
        }
        return 0
    }

    /** Full name of the ref HEAD currently points at, or null when detached. */
    private fun headTargetName(database: RefDatabase): String? =
        (database.get("HEAD") as? SymbolicRef)?.let { dereference(database, it.target) }

    /**
     * Deletes [refName] and records the deletion on HEAD when HEAD was
     * pointing at it. HEAD itself stays symbolic, exactly like Git, so a
     * later commit reports the branch as unborn.
     */
    private fun deleteRefAndRetireHeadReflog(
        repository: Repository,
        database: RefDatabase,
        refName: String,
        expected: ObjectId?,
        ident: PersonIdent,
        message: String
    ) {
        val headTarget = headTargetName(database)
        val oldId = if (refName == headTarget) database.resolve(refName) else null
        database.delete(refName, expected)
        if (oldId != null && reflogEnabled(repository, "HEAD")) {
            ReflogWriter(repository.gitDir, repository.config).append(
                "HEAD",
                oldId,
                ObjectId.ZERO,
                ident,
                message
            )
        }
    }

    private fun commandSymbolicRef(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var short = false
        var delete = false
        var quiet = false
        var recurse = true
        var reason: String? = null
        var afterTerminator = false
        val positional = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                positional.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--short" -> short = true
                argument == "-d" || argument == "--delete" -> delete = true
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "--recurse" -> recurse = true
                argument == "--no-recurse" -> recurse = false
                argument == "-m" -> {
                    reason = args.getOrNull(index + 1) ?: throw CliFailure(
                        "switch `m' requires a value",
                        exitCode = 129,
                        prefix = "error"
                    )
                    index++
                }
                argument.startsWith("-m") && argument.length > 2 ->
                    reason = argument.substring(2)
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("symbolic-ref")
                argument.startsWith("-") -> unknownOption("symbolic-ref", argument)
                else -> positional.add(argument)
            }
            index++
        }
        if (positional.isEmpty() || positional.size > 2) {
            return usageFailure("symbolic-ref", exitCode = 129)
        }
        if (delete && positional.size != 1) {
            return usageFailure("symbolic-ref", exitCode = 129)
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val database = repository.refDatabase
        val name = positional[0]

        if (delete) {
            if (name.equals("HEAD", ignoreCase = true)) {
                throw CliFailure("deleting '$name' is not allowed")
            }
            val existing = database.get(name)
                ?: throw CliFailure("ref $name does not exist")
            if (existing !is SymbolicRef) {
                throw CliFailure("ref $name is not a symbolic ref")
            }
            database.delete(name)
            return 0
        }

        if (positional.size == 1) {
            val ref = database.get(name)
            if (ref !is SymbolicRef) {
                if (quiet) return 1
                throw CliFailure("ref $name is not a symbolic ref")
            }
            var target = ref.target
            if (recurse) {
                var hops = 0
                while (true) {
                    val next = database.get(target)
                    if (next !is SymbolicRef) break
                    target = next.target
                    hops++
                    if (hops > RefDatabase.MAX_SYMBOLIC_DEPTH) {
                        throw CliFailure("symbolic ref chain is too deep at $target")
                    }
                }
            }
            out.line(if (short) shortenRef(target) else target)
            return 0
        }

        val target = positional[1]
        val oldId = database.resolve(name)
        val newId = database.resolve(target)
        database.link(name, target)
        if (oldId != null || newId != null) {
            ReflogWriter(repository.gitDir, repository.config).append(
                name,
                oldId ?: ObjectId.ZERO,
                newId ?: ObjectId.ZERO,
                reflogIdentity(host, repository),
                reason.orEmpty()
            )
        }
        return 0
    }

    private fun commandShowRef(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var includeHead = false
        var onlyHeads = false
        var onlyTags = false
        var verify = false
        var dereference = false
        var exists = false
        var quiet = false
        var hashLength: Int? = null
        var afterTerminator = false
        val patterns = mutableListOf<String>()
        for (argument in args) {
            if (afterTerminator) {
                patterns.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--head" -> includeHead = true
                argument == "--heads" || argument == "--branches" -> onlyHeads = true
                argument == "--tags" -> onlyTags = true
                argument == "--verify" -> verify = true
                argument == "-d" || argument == "--dereference" -> dereference = true
                argument == "--exists" -> exists = true
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "--hash" || argument == "-s" -> hashLength = 40
                argument.startsWith("--hash=") -> {
                    val value = argument.substringAfter('=')
                    val length = value.toIntOrNull()
                        ?: throw CliFailure("invalid hash length: $value")
                    // Git treats 0 as the default (full id); other values are
                    // clamped to the minimum unique abbreviation of 4.
                    hashLength = if (length == 0) 40 else length.coerceIn(4, 40)
                }
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("show-ref")
                argument.startsWith("-") -> unknownOption("show-ref", argument)
                else -> patterns.add(argument)
            }
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val database = repository.refDatabase
        val parser = RevisionParser(repository)

        fun emit(name: String, id: ObjectId) {
            if (hashLength != null) {
                out.line(id.name().substring(0, hashLength))
            } else {
                out.line("${id.name()} $name")
            }
        }

        fun emitPeeled(name: String, id: ObjectId) {
            if (!dereference) return
            val peeled = try {
                parser.peelTags(id)
            } catch (_: IllegalArgumentException) {
                return
            } catch (_: NoSuchObjectException) {
                return
            }
            if (peeled == id) return
            val label = "$name^{}"
            if (hashLength != null) {
                out.line("${peeled.name().substring(0, hashLength)} $label")
            } else {
                out.line("${peeled.name()} $label")
            }
        }

        if (exists) {
            if (patterns.size != 1) {
                throw CliFailure("--exists requires exactly one reference")
            }
            if (database.get(patterns.single()) == null) {
                err.line("error: reference does not exist")
                return 2
            }
            return 0
        }

        if (verify) {
            if (patterns.isEmpty()) throw CliFailure("--verify requires at least one ref")
            for (name in patterns) {
                val ref = database.get(name)
                val id = when (ref) {
                    is DirectRef -> ref.objectId
                    is SymbolicRef -> database.resolve(name)
                    null -> null
                }
                if (id == null) {
                    if (quiet) return 1
                    err.line("fatal: '$name' - not a valid ref")
                    return 128
                }
                emit(name, id)
            }
            return 0
        }

        var printed = 0
        if (includeHead) {
            val head = database.head()
            val id = when (head) {
                is DirectRef -> head.objectId
                is SymbolicRef -> database.resolve("HEAD")
                null -> null
            }
            if (id != null) {
                emit("HEAD", id)
                emitPeeled("HEAD", id)
                printed++
            }
        }

        val refs = database.list("refs/")
        for (ref in refs) {
            val matchesKind = when {
                onlyHeads && onlyTags ->
                    ref.name.startsWith("refs/heads/") || ref.name.startsWith("refs/tags/")
                onlyHeads -> ref.name.startsWith("refs/heads/")
                onlyTags -> ref.name.startsWith("refs/tags/")
                else -> true
            }
            if (!matchesKind) continue
            if (patterns.isNotEmpty() && patterns.none { matchesPattern(ref.name, it) }) continue
            val id = when (ref) {
                is DirectRef -> ref.objectId
                is SymbolicRef -> database.resolve(ref.name)
            } ?: continue
            emit(ref.name, id)
            emitPeeled(ref.name, id)
            printed++
        }
        return if (printed == 0) 1 else 0
    }

    private fun commandAdd(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var all = false
        var update = false
        var force = false
        var intentToAdd = false
        var afterTerminator = false
        val pathspecs = mutableListOf<String>()
        for (argument in args) {
            if (afterTerminator) {
                pathspecs.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-A" || argument == "--all" -> all = true
                argument == "-u" || argument == "--update" -> update = true
                argument == "-f" || argument == "--force" -> force = true
                argument == "-N" || argument == "--intent-to-add" -> intentToAdd = true
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("add")
                argument.startsWith("--") -> unknownOption("add", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            'A' -> all = true
                            'u' -> update = true
                            'f' -> force = true
                            'N' -> intentToAdd = true
                            else -> unknownOption("add", "-$flag")
                        }
                    }
                }
                else -> pathspecs.add(argument)
            }
        }

        if (all && update) {
            throw CliFailure("options '-u/--update' and '-A/--all' cannot be used together")
        }
        val repository = openWorkTreeRepository(host, workDir, gitDirOption)
        if (pathspecs.isEmpty() && !all && !update) {
            // Git treats this as a successful no-op. It is not an error even in
            // an empty repository, so scripts can probe without special-casing.
            err.line("Nothing specified, nothing added.")
            if (repository.config.getBoolean("advice", null, "addEmptyPathspec") ?: true) {
                err.line("hint: Maybe you wanted to say 'kgit add .'?")
                err.line(
                    "hint: Disable this message with " +
                        "\"kgit config set advice.addEmptyPathspec false\""
                )
            }
            return 0
        }
        val prefix = invocationPrefix(host, workDir, repository)
        val resolvedPathspecs = resolvePathspecs(pathspecs, prefix)
        val operations = IndexOperations(repository)
        val ignored = if (update) {
            emptyList()
        } else {
            operations.ignoredExplicitPaths(resolvedPathspecs, force)
        }
        val result = if (intentToAdd) {
            intentToAddPaths(repository, resolvedPathspecs, all, update, force)
        } else {
            operations.addWithResult(
                pathspecs = resolvedPathspecs,
                updateOnly = update,
                all = all,
                force = force
            )
        }
        for (warning in result.warnings) {
            err.text(if (warning.endsWith("\n")) warning else warning + "\n")
        }
        if (ignored.isNotEmpty()) {
            // Git still applies the index update for tracked files selected by
            // the same pathspec, then reports the ignored paths and exits 1.
            err.line("The following paths are ignored by one of your .gitignore files:")
            for (path in ignored) err.line(path)
            err.line("hint: Use -f if you really want to add them.")
            err.line(
                "hint: Disable this message with " +
                    "\"kgit config set advice.addIgnoredFile false\""
            )
            return 1
        }
        if (result.refused) return 1
        return 0
    }

    /**
     * Implements `git add -N/--intent-to-add`: registers untracked worktree
     * files in the index with the intent-to-add flag and the empty blob id so
     * `diff` shows their content while `commit` still refuses to include them.
     */
    private fun intentToAddPaths(
        repository: Repository,
        resolvedPathspecs: List<String>,
        all: Boolean,
        update: Boolean,
        force: Boolean
    ): AddResult {
        val workTree = repository.workTree
            ?: throw IllegalStateException("this operation must be run in a work tree")
        val ignoreRules = IgnoreRules(
            repository.gitDir,
            workTree,
            repository.config,
            repository.externalFileReader,
            repository.homeDirectory,
            repository.xdgConfigHome,
            ignoreCase = repository.ignoreCase
        )
        val attributes = GitAttributes(
            workTree,
            repository.config,
            repository.isWindows,
            gitDir = repository.gitDir
        )
        val workingTree = WorkingTree(
            workTree,
            ignoreRules,
            ignoreCase = repository.ignoreCase,
            attributes = attributes,
            repository = repository
        )
        val updateOnly = update && !all
        val requestedSpecs = resolvedPathspecs.map { Pathspec.normalize(it) }.distinct()
        val implicitAll = requestedSpecs.isEmpty()
        val specs = if (implicitAll) listOf(".") else requestedSpecs
        val compiledSpecs = specs.map { Pathspec.compile(it) }
        val walkSpecs = if (all || update || resolvedPathspecs.isEmpty()) {
            listOf(".")
        } else {
            resolvedPathspecs
        }
        // `-N -u` only considers paths already known to the index. Since
        // intent-to-add only registers untracked files, there is nothing new
        // to add in update-only mode.
        val walked = if (updateOnly) {
            emptyList()
        } else {
            workingTree.walk(walkSpecs, includeIgnored = force)
        }
        val existingWorktree = when {
            updateOnly -> emptyList()
            force -> walked
            else -> workingTree.walk(walkSpecs, includeIgnored = true)
        }
        val index = repository.indexFile.read()
        if (resolvedPathspecs.isNotEmpty()) {
            for (spec in resolvedPathspecs) {
                val compiled = Pathspec.compile(Pathspec.normalize(spec))
                val matched = existingWorktree.any {
                    Pathspec.matchesAny(it.path, listOf(compiled))
                } || index.entries.any {
                    Pathspec.matchesAny(it.path, listOf(compiled))
                }
                if (!matched) {
                    throw CliFailure("pathspec '$spec' did not match any files")
                }
            }
        }
        val sparseSkipped = LinkedHashSet<String>()
        if (!implicitAll) {
            for (entry in index.entries) {
                if (entry.stage != 0 || !entry.skipWorktree) continue
                val explicit = compiledSpecs.any { spec ->
                    !spec.matchesEverything && !spec.hasWildcard &&
                        Pathspec.matchesAny(entry.path, listOf(spec))
                }
                if (explicit) sparseSkipped.add(entry.path)
            }
        }
        val warnings = if (sparseSkipped.isEmpty()) {
            emptyList()
        } else {
            listOf(intentToAddSparseReport(sparseSkipped.toList()))
        }
        val tracked = index.entries
            .filter { it.stage == 0 }
            .map { it.path }
            .toHashSet()
        val additions = walked
            .filter { file ->
                !file.nestedRepository && file.path !in tracked &&
                    file.path.isNotEmpty() && !file.path.endsWith("/")
            }
            .distinctBy { it.path }
        if (additions.isEmpty()) {
            return AddResult(
                0,
                sparseSkipped = sparseSkipped.toList(),
                warnings = warnings
            )
        }
        val emptyBlob = ObjectId.fromString(
            "e69de29bb2d1d6434b8b29ae775ad8c2e48c5391"
        )
        repository.indexFile.update { current ->
            val builder = DirCacheBuilder(
                maxOf(current.version, 3),
                current.extensions
            )
            builder.addAll(current.entries)
            for (file in additions) {
                builder.add(
                    DirCacheEntry(
                        path = file.path,
                        objectId = emptyBlob,
                        mode = file.mode,
                        intentToAdd = true
                    )
                )
            }
            builder.build()
        }
        return AddResult(
            additions.size,
            sparseSkipped = sparseSkipped.toList(),
            warnings = warnings
        )
    }

    private fun intentToAddSparseReport(paths: List<String>): String = buildString {
        append("The following paths and/or pathspecs matched paths that exist\n")
        append("outside of your sparse-checkout definition, so will not be\n")
        append("updated in the index:\n")
        for (path in paths) append(path).append('\n')
        append("hint: If you intend to update such entries, try one of the following:\n")
        append("hint: * Use the --sparse option.\n")
        append("hint: * Disable or modify the sparsity rules.\n")
        append("hint: Disable this message with \"git config set advice.updateSparsePath false\"")
    }

    private fun commandRemove(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var recursive = false
        var cached = false
        var force = false
        var afterTerminator = false
        val pathspecs = mutableListOf<String>()
        for (argument in args) {
            if (afterTerminator) {
                pathspecs.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-r" || argument == "--recursive" -> recursive = true
                argument == "--cached" -> cached = true
                argument == "-f" || argument == "--force" -> force = true
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("rm")
                argument.startsWith("--") -> unknownOption("rm", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            'r' -> recursive = true
                            'f' -> force = true
                            else -> unknownOption("rm", "-$flag")
                        }
                    }
                }
                else -> pathspecs.add(argument)
            }
        }

        val repository = openWorkTreeRepository(host, workDir, gitDirOption)
        val prefix = invocationPrefix(host, workDir, repository)
        IndexOperations(repository).remove(
            pathspecs = resolvePathspecs(pathspecs, prefix),
            cached = cached,
            force = force,
            recursive = recursive,
            onRemoved = { path -> out.line("rm '$path'") }
        )
        return 0
    }

    private fun commandLsFiles(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var showStage = false
        var showCached = false
        var showOthers = false
        var showDeleted = false
        var showModified = false
        var zeroTerminated = false
        var excludeStandard = false
        var afterTerminator = false
        val rawPathspecs = mutableListOf<String>()

        for (argument in args) {
            if (afterTerminator) {
                rawPathspecs.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-s" || argument == "--stage" -> showStage = true
                argument == "-c" || argument == "--cached" -> showCached = true
                argument == "-o" || argument == "--others" -> showOthers = true
                argument == "-d" || argument == "--deleted" -> showDeleted = true
                argument == "-m" || argument == "--modified" -> showModified = true
                argument == "-z" -> zeroTerminated = true
                argument == "--exclude-standard" -> excludeStandard = true
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("ls-files")
                argument.startsWith("--") -> unknownOption("ls-files", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            's' -> showStage = true
                            'c' -> showCached = true
                            'o' -> showOthers = true
                            'd' -> showDeleted = true
                            'm' -> showModified = true
                            'z' -> zeroTerminated = true
                            else -> unknownOption("ls-files", "-$flag")
                        }
                    }
                }
                else -> rawPathspecs.add(argument)
            }
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val prefix = invocationPrefix(host, workDir, repository)
        val resolvedSpecs = if (rawPathspecs.isEmpty()) {
            // Git restricts `ls-files` to the current directory by default. The
            // invocation directory is a literal path, never a pattern.
            listOf(resolvePathspec(prefix, "."))
        } else {
            resolvePathspecs(rawPathspecs, prefix)
        }.map { Pathspec.compile(it) }.distinct()
        val index = repository.indexFile.read()
        val quotePaths = repository.config.getBoolean("core", null, "quotepath") ?: true

        fun inPathspec(path: String): Boolean = Pathspec.matchesAny(path, resolvedSpecs)

        // Git groups `--others` ahead of every index-derived selector. Each
        // group is sorted by path, and `-s` only decorates index entries.
        val othersItems = mutableListOf<LsItem>()
        val indexItems = mutableListOf<LsItem>()
        val anySelector = showOthers || showDeleted || showModified
        // `-s` implies `-c`: stage output contains all cached entries.
        if (showCached || showStage || !anySelector) {
            for (entry in index.entries) {
                if (!inPathspec(entry.path)) continue
                indexItems.add(LsItem(entry.path, entry.pathBytes, entry))
            }
        }

        if (showDeleted) {
            val workTree = repository.workTree
                ?: throw CliFailure("this operation must be run in a work tree")
            for (entry in index.entries) {
                if (entry.stage != 0 || !inPathspec(entry.path)) continue
                // Sparse checkouts and assume-unchanged entries are trusted
                // even when the file is absent from the worktree.
                if (entry.skipWorktree || entry.assumeValid) continue
                val missing = !workTree.exists(entry.path) ||
                    (!entry.mode.isGitlink && workTree.isDirectory(entry.path))
                if (missing) {
                    indexItems.add(LsItem(entry.path, entry.pathBytes, entry))
                }
            }
        }

        if (showModified) {
            val workTree = repository.workTree
                ?: throw CliFailure("this operation must be run in a work tree")
            val workingTree = WorkingTree(
                workTree,
                IgnoreRules(
                    repository.gitDir,
                    workTree,
                    repository.config,
                    repository.externalFileReader,
                    repository.homeDirectory
                )
            )
            for (entry in index.entries) {
                if (entry.stage != 0 || !inPathspec(entry.path)) continue
                if (entry.skipWorktree || entry.assumeValid) continue
                // Git reports a tracked path missing from the worktree as
                // modified as well as deleted; `-m -d` consequently prints it
                // twice, exactly like the C implementation.
                val missing = !workTree.exists(entry.path) ||
                    (!entry.mode.isGitlink && workTree.isDirectory(entry.path))
                if (missing || !workingTree.isUpToDate(entry)) {
                    indexItems.add(LsItem(entry.path, entry.pathBytes, entry))
                }
            }
        }

        if (showOthers) {
            val workTree = repository.workTree
                ?: throw CliFailure("this operation must be run in a work tree")
            val workingTree = WorkingTree(
                workTree,
                IgnoreRules(
                    repository.gitDir,
                    workTree,
                    repository.config,
                    repository.externalFileReader,
                    repository.homeDirectory
                )
            )
            val tracked = index.entries.map { it.path }.toHashSet()
            val files = workingTree.walk(
                pathspecs = listOf("."),
                includeIgnored = !excludeStandard,
                includeNestedRepositories = true
            )
            for (file in files) {
                // A tracked submodule is stored without the trailing slash the
                // walk adds to an embedded-repository boundary.
                if (file.path in tracked ||
                    (file.nestedRepository && file.path.removeSuffix("/") in tracked)
                ) {
                    continue
                }
                if (!inPathspec(file.path)) continue
                othersItems.add(
                    LsItem(file.path, file.path.encodeToByteArray(), entry = null)
                )
            }
        }

        // Like Git, an empty result is a successful match of zero paths.
        if (othersItems.isEmpty() && indexItems.isEmpty()) return 0

        val pathOrder = Comparator<LsItem> { left, right ->
            comparePathBytes(left.pathBytes, right.pathBytes)
        }
        othersItems.sortWith(pathOrder)
        indexItems.sortWith { left, right ->
            val byPath = comparePathBytes(left.pathBytes, right.pathBytes)
            if (byPath != 0) byPath
            else (left.entry?.stage ?: 0).compareTo(right.entry?.stage ?: 0)
        }

        for (item in othersItems + indexItems) {
            val entry = item.entry
            if (showStage && entry != null) {
                out.text(
                    entry.mode.toString().padStart(6, '0') + " " +
                        entry.objectId.name() + " " + entry.stage + "\t"
                )
            }
            // Index entries retain their raw path bytes; trimming the invocation
            // prefix and quoting happen on those bytes, not on a lossy String.
            val displayBytes = displayPathBytes(item.pathBytes, prefix.encodeToByteArray())
            if (zeroTerminated) {
                out.bytes(displayBytes)
                out.bytes(byteArrayOf(0))
            } else {
                out.bytes(quotePathBytes(displayBytes, quotePaths))
                out.line()
            }
        }
        return 0
    }

    private fun commandWriteTree(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        if (args.any { it == "-h" || it == "--help" }) {
            throw HelpRequested("write-tree")
        }
        args.firstOrNull { it.startsWith("-") && it != "--" }?.let {
            unknownOption("write-tree", it)
        }
        val repository = openRepository(host, workDir, gitDirOption)
        val index = repository.indexFile.read()
        val tree = TreeBuilder(repository.objectDatabase).writeTree(index)
        out.line(tree.name())
        return 0
    }

    private fun commandCommitTree(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        val parents = mutableListOf<String>()
        val messageParts = mutableListOf<CommitMessage.Input>()
        var treeSpec: String? = null
        var afterTerminator = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                if (treeSpec != null) throw CliFailure("too many arguments")
                treeSpec = argument
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-p" -> {
                    parents.add(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("-p") && argument.length > 2 ->
                    parents.add(argument.substring(2))
                argument == "-m" -> {
                    messageParts.add(
                        CommitMessage.message(requiredOptionValue(args, index, argument))
                    )
                    index++
                }
                argument == "-F" -> {
                    val name = requiredOptionValue(args, index, argument)
                    messageParts.add(
                        CommitMessage.fileContent(readMessageFile(host, name, workDir))
                    )
                    index++
                }
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("commit-tree")
                argument.startsWith("-") -> unknownOption("commit-tree", argument)
                else -> {
                    if (treeSpec != null) throw CliFailure("too many arguments")
                    treeSpec = argument
                }
            }
            index++
        }

        val spec = treeSpec
            ?: usageFailure("commit-tree")
        val repository = openRepository(host, workDir, gitDirOption)
        val parser = RevisionParser(repository)
        val tree = try {
            parser.resolve("$spec^{tree}")
        } catch (exception: IllegalArgumentException) {
            throw CliFailure("'$spec' is not a tree: ${exception.message}")
        }
        val parentIds = parents.map { parent ->
            try {
                parser.resolve("$parent^{commit}")
            } catch (exception: IllegalArgumentException) {
                throw CliFailure("'$parent' is not a commit: ${exception.message}")
            }
        }
        val identities = IdentityResolver(
            repository.config,
            host.env,
            host.currentEpochSeconds(),
            host.currentOffsetMinutes()
        ).resolveIdentities()
        val message = if (messageParts.isEmpty()) {
            // git commit-tree reads the message from standard input when no -m
            // or -F option is supplied.
            host.readStdin()
        } else {
            CommitMessage.compose(messageParts)
        }
        val commit = CommitBuilder(repository.objectDatabase).createCommit(
            tree = tree,
            parents = parentIds,
            author = identities.author,
            committer = identities.committer,
            messageBytes = message
        )
        out.line(commit.name())
        return 0
    }

    private fun readRawIndex(repository: Repository): ByteArray? =
        if (repository.gitDir.isFile("index")) repository.gitDir.read("index") else null

    private fun restoreRawIndex(repository: Repository, bytes: ByteArray?) {
        if (bytes == null) {
            if (repository.gitDir.isFile("index")) repository.gitDir.delete("index")
        } else {
            repository.gitDir.write("index", bytes)
        }
    }

    private fun commandCommit(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var all = false
        var allowEmpty = false
        var amend = false
        var noEdit = false
        var quiet = false
        var sawMessageOption = false
        var sawFileOption = false
        var resetAuthor = false
        var author: String? = null
        var afterTerminator = false
        val messageParts = mutableListOf<CommitMessage.Input>()
        val pathspecs = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                pathspecs.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-a" || argument == "--all" -> all = true
                argument == "--allow-empty" -> allowEmpty = true
                argument == "--amend" -> amend = true
                argument == "--no-edit" -> noEdit = true
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "--reset-author" -> resetAuthor = true
                argument == "--author" -> {
                    author = requiredOptionValue(args, index, argument)
                    index++
                }
                argument.startsWith("--author=") -> author = argument.substringAfter('=')
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("commit")
                argument.startsWith("--") -> unknownOption("commit", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    var position = 1
                    while (position < argument.length) {
                        when (val flag = argument[position]) {
                            'a' -> all = true
                            'q' -> quiet = true
                            'm', 'F' -> {
                                val remainder = argument.substring(position + 1)
                                var value = remainder
                                if (value.isEmpty()) {
                                    value = args.getOrNull(index + 1)
                                        ?: throw CliFailure("option -$flag requires a value")
                                    index++
                                }
                                messageParts.add(
                                    if (flag == 'm') {
                                        sawMessageOption = true
                                        CommitMessage.message(value)
                                    } else {
                                        sawFileOption = true
                                        CommitMessage.fileContent(
                                            readMessageFile(host, value, workDir)
                                        )
                                    }
                                )
                                position = argument.length
                                continue
                            }
                            else -> unknownOption("commit", "-$flag")
                        }
                        position++
                    }
                }
                else -> pathspecs.add(argument)
            }
            index++
        }

        if (sawMessageOption && sawFileOption) {
            throw CliFailure("options '-m' and '-F' cannot be used together")
        }

        if (pathspecs.isNotEmpty() && all) {
            throw CliFailure(
                "paths '${pathspecs.joinToString(" ")} ...' with -a does not make sense"
            )
        }
        if (resetAuthor && author != null) {
            throw CliFailure("options '--reset-author' and '--author' cannot be used together")
        }
        if (resetAuthor && !amend) {
            throw CliFailure("--reset-author can be used only with -C, -c or --amend.")
        }

        val repository = openWorkTreeRepository(host, workDir, gitDirOption)
        val mergeState = MergeState(repository.gitDir)
        val mergeInProgress = mergeState.isMergeInProgress()
        if (pathspecs.isNotEmpty() && mergeInProgress) {
            err.line("fatal: cannot do a partial commit during a merge.")
            return 128
        }
        val amendBaseCommit = if (amend) {
            if (mergeInProgress) {
                err.line("fatal: You are in the middle of a merge -- cannot amend.")
                return 128
            }
            val headId = repository.headCommitId()
            if (headId == null) {
                err.line("fatal: You have nothing to amend.")
                return 128
            }
            Commit.parse(repository.objectDatabase.readRaw(headId).data)
        } else {
            null
        }
        val partialSpecs = if (pathspecs.isNotEmpty()) {
            pathspecs.map { Pathspec.compile(Pathspec.normalize(it)) }
        } else {
            emptyList()
        }
        val originalIndex = if (pathspecs.isNotEmpty()) repository.indexFile.read() else null
        if (originalIndex != null) {
            val known = LinkedHashSet<String>()
            originalIndex.entries.forEach { known.add(it.path) }
            val headTree = headTreeId(repository)
            if (headTree != null) {
                TreeFlattener(repository.objectDatabase)
                    .flatten(headTree)
                    .forEach { known.add(it.path) }
            }
            val unmatched = partialSpecs.filter { spec -> known.none { spec.matches(it) } }
            if (unmatched.isNotEmpty()) {
                for (spec in unmatched) {
                    err.line(
                        "error: pathspec '${spec.pattern}' did not match any file(s) " +
                            "known to git"
                    )
                }
                return 1
            }
        }
        if (messageParts.isEmpty()) {
            if (noEdit && amendBaseCommit != null) {
                // Git's --no-edit reuses HEAD's message verbatim for an
                // amendment, including its paragraphs and trailing newline.
                messageParts.add(
                    CommitMessage.fileContent(amendBaseCommit.messageBytes)
                )
            } else {
                val mergeMessage = if (mergeInProgress) mergeState.mergeMessage() else null
                if (mergeMessage != null) {
                    // Git reuses MERGE_MSG when no -m/-F was supplied. Keeping
                    // the file content as one input preserves its paragraphs
                    // verbatim.
                    messageParts.add(CommitMessage.fileContent(mergeMessage))
                } else {
                    val squashMessage = mergeState.squashMessage()
                    if (squashMessage != null) {
                        // A squashed merge uses SQUASH_MSG and appends the
                        // conflict comments Git keeps in MERGE_MSG verbatim.
                        val conflictMessage = mergeState.rawMergeMessage()
                        val combined = if (conflictMessage != null) {
                            squashMessage + conflictMessage
                        } else {
                            squashMessage
                        }
                        messageParts.add(CommitMessage.fileContent(combined))
                    } else {
                        throw CliFailure(
                            "no commit message was given (use -m or -F; interactive " +
                                "editors are not supported)",
                            exitCode = 1
                        )
                    }
                }
            }
        }

        // `commit -a` stages tracked files (including resolutions of unmerged
        // paths) before the unmerged check, like Git. Otherwise a resolved
        // conflict would still be rejected merely because the index has not
        // been updated yet. Git stages through a temporary index, so every
        // failure path (nothing to commit, empty message, unmerged index, ...)
        // must leave the real index byte-for-byte untouched.
        val rawIndexBefore = if (all || pathspecs.isNotEmpty()) {
            readRawIndex(repository)
        } else {
            null
        }
        var commitCreated = false
        var partialCandidate: DirCache? = null
        try {
            if (pathspecs.isNotEmpty()) {
                val headTree = headTreeId(repository)
                val base = if (headTree != null) {
                    IndexBuilder.fromTree(repository.objectDatabase, headTree)
                } else {
                    DirCache(emptyList())
                }
                // The temporary index starts from HEAD, but selected paths
                // that only exist in the real index (a staged new file) must
                // still be known to `add` so a missing worktree file stages a
                // deletion instead of failing the pathspec match.
                val builder = DirCacheBuilder(base.version, base.extensions)
                builder.addAll(base.entries)
                if (originalIndex != null) {
                    for (entry in originalIndex.entries) {
                        if (entry.stage == 0 &&
                            partialSpecs.any { it.matches(entry.path) }
                        ) {
                            builder.add(entry)
                        }
                    }
                }
                repository.indexFile.update { builder.build() }
                IndexOperations(repository).add(pathspecs)
                partialCandidate = repository.indexFile.read()
            }
            if (all) {
                IndexOperations(repository).add(pathspecs = emptyList(), updateOnly = true)
            }

            val unmerged = repository.indexFile.read().entries
                .filter { it.stage != 0 }
                .map { it.path }
                .distinct()
            if (unmerged.isNotEmpty()) {
                for (path in unmerged) out.line("U\t$path")
                err.line("error: Committing is not possible because you have unmerged files.")
                err.line("hint: Fix them up in the work tree, and then use 'kgit add/rm <file>'")
                err.line("hint: as appropriate to mark resolution and make a commit.")
                err.line("fatal: Exiting because of an unresolved conflict.")
                return 128
            }

            val identities = IdentityResolver(
                repository.config,
                host.env,
                host.currentEpochSeconds(),
                host.currentOffsetMinutes()
            ).resolveIdentities(author)
            val message = CommitMessage.cleanupWhitespace(CommitMessage.compose(messageParts))
            repository.gitDir.write("COMMIT_EDITMSG", message)
            val subject = CommitMessage.subject(message)
            val currentIndex = repository.indexFile.read()
            val candidateTree = TreeBuilder(repository.objectDatabase).writeTree(currentIndex)
            val baseTree = headTreeId(repository) ?: TreeBuilder.EMPTY_TREE_ID
            if ((candidateTree != baseTree || allowEmpty || mergeInProgress || amend) &&
                message.isEmpty()
            ) {
                // Match git: an empty cleaned message is an error when a commit
                // would be created, but "nothing to commit" wins over it otherwise.
                err.line("Aborting commit due to empty commit message.")
                return 1
            }
            val root = repository.headCommitId() == null
            val reflogMessage = when {
                amend -> null
                mergeInProgress -> "commit (merge): ${CommitMessage.firstLine(message)}"
                root -> "commit (initial): ${CommitMessage.firstLine(message)}"
                else -> "commit: ${CommitMessage.firstLine(message)}"
            }

            val result = try {
                if (amend) {
                    val amendAuthor = when {
                        resetAuthor -> identities.author
                        author == null -> {
                            // Without an explicit --author, --amend keeps the original
                            // author identity even when GIT_AUTHOR_* is set.
                            null
                        }
                        else -> {
                            // --author replaces name/email but keeps the original
                            // author timestamp.
                            PersonIdent(
                                identities.author.name,
                                identities.author.email,
                                amendBaseCommit!!.author.whenSeconds,
                                amendBaseCommit.author.tzOffsetMinutes
                            )
                        }
                    }
                    CommitService(repository).amend(
                        author = amendAuthor,
                        committer = identities.committer,
                        messageBytes = message,
                        allowEmpty = allowEmpty
                    )
                } else {
                    CommitService(repository).commit(
                        author = identities.author,
                        committer = identities.committer,
                        messageBytes = message,
                        allowEmpty = allowEmpty,
                        reflogMessage = reflogMessage
                    )
                }
            } catch (_: NothingToCommitException) {
                if (all) restoreRawIndex(repository, rawIndexBefore)
                if (amend) {
                    // Git uses a dedicated three-line message for an amendment
                    // that would leave the commit empty. It is an ordinary
                    // command failure (exit 1), not a fatal repository error.
                    err.line("You asked to amend the most recent commit, but doing so would make")
                    err.line("it empty. You can repeat your command with --allow-empty, or you can")
                    err.line("remove the commit entirely with \"kgit reset HEAD^\".")
                    return 1
                }
                val status = StatusService(repository).compute()
                val prefix = invocationPrefix(host, workDir, repository)
                printLongStatus(
                    out,
                    repository,
                    status,
                    repository.config.getBoolean("core", null, "quotepath") ?: true,
                    prefix.encodeToByteArray(),
                    statusRawPathResolver(repository)
                )
                return 1
            }

            commitCreated = true
            if (originalIndex != null && partialCandidate != null) {
                val builder = DirCacheBuilder(
                    originalIndex.version,
                    originalIndex.extensions
                )
                for (entry in originalIndex.entries) {
                    if (partialSpecs.none { it.matches(entry.path) }) {
                        // Unselected paths keep their index content. Clearing
                        // the stat data makes the next status hash them instead
                        // of trusting a same-second/size coincidence after the
                        // partial commit rewrote the index.
                        builder.add(entry.withStat(0, 0))
                    }
                }
                for (entry in partialCandidate.entries) {
                    if (partialSpecs.any { it.matches(entry.path) }) builder.add(entry)
                }
                repository.indexFile.update { builder.build() }
            }
            for (warning in result.warnings) {
                err.line("warning: $warning")
            }

            if (!quiet) {
                val branch = repository.headBranchName() ?: "detached HEAD"
                val rootMarker = if (result.isRoot && !amend) "(root-commit) " else ""
                out.line(
                    "[$branch $rootMarker${abbreviate(repository, result.id, 7)}] $subject"
                )
                // An amendment is compared with the new commit's first parent, not
                // with the old HEAD it replaced.
                if (!mergeInProgress) {
                    val previousTree = result.parents.firstOrNull()?.let { parent ->
                        Commit.parse(repository.objectDatabase.readRaw(parent).data).tree
                    }
                    printCommitSummary(out, repository, previousTree, result.tree)
                }
            }
            return 0
        } finally {
            if ((all || pathspecs.isNotEmpty()) && !commitCreated) {
                restoreRawIndex(repository, rawIndexBefore)
            }
        }
    }

    private fun commandLog(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var pretty: LogPretty? = null
        var dateStyle: LogDateStyle? = null
        var firstParent = false
        var maxCount: Int? = null
        var allRefs = false
        var patch = false
        var stat = false
        var nameOnly = false
        var nameStatus = false
        var noPatch = false
        var graph = false
        var authorDateOrder = false
        var afterTerminator = false
        val revisions = mutableListOf<String>()
        val rawPathspecs = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                rawPathspecs.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--oneline" -> pretty = LogPretty.Oneline(fullHash = false)
                argument == "--first-parent" -> firstParent = true
                argument == "--author-date-order" -> authorDateOrder = true
                argument == "--all" -> allRefs = true
                argument == "--no-patch" || argument == "-s" -> noPatch = true
                argument == "--graph" -> graph = true
                argument == "-p" || argument == "--patch" || argument == "-u" -> patch = true
                argument == "--stat" -> stat = true
                argument == "--name-only" -> nameOnly = true
                argument == "--name-status" -> nameStatus = true
                argument == "-n" -> {
                    maxCount = parseCount(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("-n") && argument.length > 2 ->
                    maxCount = parseCount(argument.substring(2))
                argument.startsWith("-") && argument.length > 1 &&
                    argument.substring(1).all { it.isDigit() } ->
                    maxCount = parseCount(argument.substring(1))
                argument == "--max-count" -> {
                    maxCount = parseCount(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--max-count=") ->
                    maxCount = parseCount(argument.substringAfter('='))
                argument == "--format" -> {
                    pretty = parsePrettyValue(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--format=") ->
                    pretty = parsePrettyValue(argument.substringAfter('='))
                argument.startsWith("--pretty=") ->
                    pretty = parsePrettyValue(argument.substringAfter("--pretty="))
                argument == "--date" -> {
                    dateStyle = parseDateStyle(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--date=") ->
                    dateStyle = parseDateStyle(argument.substringAfter("--date="))
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("log")
                argument.startsWith("-") -> unknownOption("log", argument)
                else -> revisions.add(argument)
            }
            index++
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val parser = RevisionParser(repository)
        val prefix = invocationPrefix(host, workDir, repository)

        // Resolve arguments that name paths rather than revisions. A missing
        // range like `a..txt` is a path when such a file exists, matching Git's
        // disambiguation for existing paths.
        val revisionSpecs = mutableListOf<String>()
        for (spec in revisions) {
            if (isExistingPath(repository, prefix, spec)) {
                val range = isRevisionRange(parser, spec)
                if (!range) {
                    val resolved = try {
                        parser.resolve(spec)
                        true
                    } catch (_: IllegalArgumentException) {
                        false
                    }
                    if (resolved) throw ambiguousArgument(spec)
                    rawPathspecs.add(spec)
                } else {
                    val resolved = try {
                        parser.resolveRange(spec)
                        true
                    } catch (_: IllegalArgumentException) {
                        false
                    }
                    if (resolved) throw ambiguousArgument(spec)
                    rawPathspecs.add(spec)
                }
            } else {
                revisionSpecs.add(spec)
            }
        }
        val pathspecs = compilePathspecs(resolvePathspecs(rawPathspecs, prefix))

        val explicitRevision = revisionSpecs.isNotEmpty()
        if (!explicitRevision && !allRefs) {
            if (repository.headCommitId() == null) {
                val branch = repository.headBranchName() ?: "HEAD"
                throw CliFailure("your current branch '$branch' does not have any commits yet")
            }
        }

        val starts = LinkedHashSet<ObjectId>()
        val exclusions = LinkedHashSet<ObjectId>()
        if (allRefs) {
            starts.addAll(parser.allRefCommits())
        }
        if (revisionSpecs.isEmpty() && !allRefs) {
            starts.add(resolveCommitRevision(parser, "HEAD", "HEAD"))
        }
        for (spec in revisionSpecs) {
            when {
                isRevisionRange(parser, spec) -> {
                    val range = try {
                        parser.resolveRange(spec)
                    } catch (exception: IllegalArgumentException) {
                        throw CliFailure("unknown revision: $spec (${exception.message})")
                    }
                    if (range.symmetric) {
                        val left = resolveCommitRevision(
                            parser,
                            range.fromExclusive!!,
                            spec
                        )
                        val right = resolveCommitRevision(parser, range.toInclusive, spec)
                        starts.add(left)
                        starts.add(right)
                        exclusions.addAll(
                            MergeBase.findBest(repository, left, right)
                        )
                    } else {
                        range.fromExclusive?.let {
                            exclusions.add(resolveCommitRevision(parser, it, spec))
                        }
                        starts.add(resolveCommitRevision(parser, range.toInclusive, spec))
                    }
                }
                spec.endsWith("^@") || spec.endsWith("^!") -> {
                    val set = try {
                        parser.resolveRevisionSet(spec)
                    } catch (exception: IllegalArgumentException) {
                        throw CliFailure("unknown revision: $spec (${exception.message})")
                    }
                    for (id in set.includes) {
                        val commit = try {
                            parser.peelToCommit(id, spec)
                        } catch (_: IllegalArgumentException) {
                            continue
                        }
                        starts.add(commit)
                    }
                    for (id in set.excludes) {
                        exclusions.add(resolveCommitRevision(parser, id, spec))
                    }
                }
                spec.startsWith("^") -> {
                    val id = try {
                        parser.resolveExclusion(spec)
                    } catch (exception: IllegalArgumentException) {
                        throw CliFailure("unknown revision: $spec (${exception.message})")
                    }
                    exclusions.add(resolveCommitRevision(parser, id, spec))
                }
                else -> {
                    val id = try {
                        parser.resolve(spec)
                    } catch (exception: IllegalArgumentException) {
                        throw CliFailure("unknown revision: $spec (${exception.message})")
                    }
                    // Git treats a blob or tree revision as an empty history
                    // instead of failing.
                    val commit = try {
                        parser.peelToCommit(id, spec)
                    } catch (_: IllegalArgumentException) {
                        continue
                    }
                    starts.add(commit)
                }
            }
        }

        if (starts.isEmpty()) return 0

        val walk = RevWalk(repository)
        for (start in starts) walk.markStart(start)
        for (exclusion in exclusions) walk.markUninteresting(exclusion)
        walk.sort(
            when {
                firstParent -> RevSort.FIRST_PARENT
                graph -> RevSort.TOPO
                authorDateOrder -> RevSort.AUTHOR_DATE_DESC
                else -> RevSort.COMMIT_TIME_DESC
            }
        )
        val prettySpec = pretty ?: LogPretty.Preset("medium")
        val diffMode = when {
            noPatch -> DiffDisplay.NONE
            nameStatus -> DiffDisplay.NAME_STATUS
            nameOnly -> DiffDisplay.NAME_ONLY
            stat -> DiffDisplay.STAT
            patch -> DiffDisplay.PATCH
            else -> DiffDisplay.NONE
        }
        val quotePaths = repository.config.getBoolean("core", null, "quotepath") ?: true
        val diffService = if (diffMode == DiffDisplay.NONE) null else DiffService(repository)
        val formatter = if (diffMode == DiffDisplay.NONE) {
            null
        } else {
            UnifiedDiffFormatter(
                UnifiedDiffOptions(
                    nameOnly = diffMode == DiffDisplay.NAME_ONLY,
                    nameStatus = diffMode == DiffDisplay.NAME_STATUS,
                    stat = diffMode == DiffDisplay.STAT,
                    quotePaths = quotePaths
                )
            )
        }
        val decorations = RefDecorations(repository)
        val nowEpochSeconds = host.currentEpochSeconds()
        val localOffsetMinutes = host.currentOffsetMinutes()
        val limit = maxCount ?: Int.MAX_VALUE
        val graphRenderer = if (graph) LogGraph() else null
        var printed = 0
        while (printed < limit) {
            val commit = walk.next() ?: break
            if (pathspecs.isNotEmpty() &&
                !commitMatchesPathspecs(repository, commit, pathspecs)
            ) {
                continue
            }
            graphRenderer?.update(
                commit.id,
                commit.commit.parents.take(if (firstParent) 1 else 2)
            )
            if (printed > 0) {
                when (prettySpec) {
                    is LogPretty.Oneline -> Unit
                    is LogPretty.Format -> {
                        if (!prettySpec.terminator) {
                            // `format:` has no terminator of its own, so Git
                            // writes one newline before the next record. When
                            // the previous record ended with patch/stat output
                            // this becomes the blank line between commits.
                            if (graphRenderer != null) {
                                out.line(graphRenderer.separatorLine())
                            } else {
                                out.text("\n")
                            }
                        }
                    }
                    is LogPretty.Preset -> {
                        if (prettySpec.multiline) {
                            if (graphRenderer != null) {
                                out.line(graphRenderer.separatorLine())
                            } else {
                                out.line()
                            }
                        }
                    }
                }
            }
            when (prettySpec) {
                is LogPretty.Oneline -> {
                    val hash = if (prettySpec.fullHash) {
                        commit.id.name()
                    } else {
                        abbreviate(repository, commit.id, 7)
                    }
                    val rendered = "$hash ${displaySubject(commit.commit.message)}"
                    if (graphRenderer != null) {
                        out.line(graphRenderer.commitLine() + rendered)
                        while (graphRenderer.hasPendingLines()) {
                            out.line(graphRenderer.nextLine())
                        }
                    } else {
                        out.line(rendered)
                    }
                }
                is LogPretty.Format -> {
                    val rendered = formatCommit(
                        repository,
                        commit,
                        prettySpec.text,
                        dateStyle,
                        decorations,
                        nowEpochSeconds,
                        localOffsetMinutes
                    )
                    if (graphRenderer != null) {
                        printGraphText(
                            graphRenderer,
                            out,
                            rendered,
                            prettySpec.terminator
                        )
                    } else {
                        out.text(rendered)
                        if (prettySpec.terminator) out.text("\n")
                    }
                }
                is LogPretty.Preset -> {
                    if (graphRenderer != null) {
                        val buffer = StringBuilder()
                        val buffered = Output(StringBuilderCliOutput(buffer))
                        printPrettyCommit(
                            buffered,
                            repository,
                            commit,
                            prettySpec.name,
                            dateStyle,
                            decorations,
                            nowEpochSeconds,
                            localOffsetMinutes
                        )
                        printGraphText(graphRenderer, out, buffer.toString(), true)
                    } else {
                        printPrettyCommit(
                            out,
                            repository,
                            commit,
                            prettySpec.name,
                            dateStyle,
                            decorations,
                            nowEpochSeconds,
                            localOffsetMinutes
                        )
                    }
                }
            }
            // Git omits the diff for a merge commit unless a combined diff is
            // requested; kGit's log never synthesizes one.
            val entries = if (diffMode == DiffDisplay.NONE ||
                commit.commit.parents.size > 1
            ) {
                emptyList()
            } else {
                diffService!!.commitToParent(commit.id, pathspecs)
            }
            val diffOutput = formatter?.format(entries) ?: ByteArray(0)
            if (diffOutput.isNotEmpty()) {
                when (prettySpec) {
                    is LogPretty.Oneline -> Unit
                    is LogPretty.Format -> {
                        if (prettySpec.terminator) out.line() else out.text("\n")
                    }
                    is LogPretty.Preset -> if (prettySpec.blankBeforeDiff) {
                        if (graphRenderer != null) {
                            out.line(graphRenderer.paddingLine())
                        } else {
                            out.line()
                        }
                    }
                }
                if (graphRenderer != null) {
                    val padding = graphRenderer.paddingLine().encodeToByteArray()
                    val newline = byteArrayOf('\n'.code.toByte())
                    val end = if (diffOutput.isNotEmpty() &&
                        diffOutput[diffOutput.size - 1] == '\n'.code.toByte()
                    ) {
                        diffOutput.size - 1
                    } else {
                        diffOutput.size
                    }
                    var start = 0
                    while (true) {
                        var cursor = start
                        while (cursor < end && diffOutput[cursor] != '\n'.code.toByte()) {
                            cursor++
                        }
                        out.bytes(padding)
                        out.bytes(diffOutput.copyOfRange(start, cursor))
                        out.bytes(newline)
                        if (cursor >= end) break
                        start = cursor + 1
                    }
                } else {
                    out.bytes(diffOutput)
                }
            }
            printed++
        }
        return 0
    }

    private fun commandRevList(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var countOnly = false
        var maxCount: Int? = null
        var reverse = false
        var topoOrder = false
        var authorDateOrder = false
        var firstParent = false
        var showParents = false
        var objectsMode = false
        var objectsEdge = false
        var boundary = false
        var abbrevRequested = false
        var abbrevLength: Int? = null
        var noMerges = false
        var onlyMerges = false
        var allRefs = false
        var branches = false
        var tags = false
        var remotes = false
        var notMode = false
        var afterTerminator = false
        val revisions = mutableListOf<Pair<String, Boolean>>()
        val rawPathspecs = mutableListOf<String>()

        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                rawPathspecs.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--all" -> allRefs = true
                argument == "--branches" -> branches = true
                argument == "--tags" -> tags = true
                argument == "--remotes" -> remotes = true
                argument == "--count" -> countOnly = true
                argument == "--reverse" -> reverse = true
                argument == "--topo-order" -> {
                    topoOrder = true
                    authorDateOrder = false
                }
                argument == "--date-order" -> {
                    topoOrder = false
                    authorDateOrder = false
                }
                argument == "--author-date-order" -> {
                    topoOrder = false
                    authorDateOrder = true
                }
                argument == "--first-parent" -> firstParent = true
                argument == "--parents" -> showParents = true
                argument == "--objects" -> objectsMode = true
                argument == "--objects-edge" -> {
                    objectsMode = true
                    objectsEdge = true
                    boundary = true
                }
                argument == "--boundary" -> boundary = true
                argument == "--no-merges" -> {
                    noMerges = true
                    onlyMerges = false
                }
                argument == "--merges" -> {
                    onlyMerges = true
                    noMerges = false
                }
                argument == "--abbrev-commit" -> {
                    abbrevRequested = true
                    abbrevLength = null
                }
                argument.startsWith("--abbrev-commit=") -> {
                    abbrevRequested = true
                    abbrevLength = parseAbbrevLength(argument.substringAfter('='))
                }
                argument == "--no-abbrev-commit" -> {
                    abbrevRequested = false
                    abbrevLength = null
                }
                argument == "--not" -> notMode = !notMode
                argument == "-n" -> {
                    maxCount = parseCount(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("-n") && argument.length > 2 ->
                    maxCount = parseCount(argument.substring(2))
                argument.startsWith("-") && argument.length > 1 &&
                    argument.substring(1).all { it.isDigit() } ->
                    maxCount = parseCount(argument.substring(1))
                argument == "--max-count" -> {
                    maxCount = parseCount(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--max-count=") ->
                    maxCount = parseCount(argument.substringAfter('='))
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("rev-list")
                argument.startsWith("-") -> unknownOption("rev-list", argument)
                else -> revisions.add(argument to notMode)
            }
            index++
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val parser = RevisionParser(repository)
        val prefix = invocationPrefix(host, workDir, repository)

        // Resolve names that are paths rather than revisions, matching the
        // disambiguation `log` uses for existing paths such as `a..txt`.
        val revisionSpecs = mutableListOf<Pair<String, Boolean>>()
        for ((spec, negated) in revisions) {
            if (isExistingPath(repository, prefix, spec)) {
                val isRange = isRevisionRange(parser, spec)
                val resolved = try {
                    if (isRange) parser.resolveRange(spec) else parser.resolve(spec)
                    true
                } catch (_: IllegalArgumentException) {
                    false
                }
                if (resolved) throw ambiguousArgument(spec)
                rawPathspecs.add(spec)
            } else {
                revisionSpecs.add(spec to negated)
            }
        }
        val pathspecs = compilePathspecs(resolvePathspecs(rawPathspecs, prefix))

        val starts = LinkedHashSet<ObjectId>()
        val exclusions = LinkedHashSet<ObjectId>()
        val tagObjectLines = LinkedHashSet<Pair<ObjectId, String>>()
        val extraRefObjects = LinkedHashMap<ObjectId, String?>()
        fun addNonCommitRefObjects(prefix: String) {
            for (ref in repository.refDatabase.list(prefix)) {
                val id = repository.refDatabase.resolve(ref.name) ?: continue
                val raw = repository.objectDatabase.readRaw(id)
                when (raw.type) {
                    ObjectType.COMMIT -> Unit
                    ObjectType.TAG -> {
                        extraRefObjects[id] = ref.name.removePrefix("refs/tags/")
                        // An annotated tag's peeled non-commit target is part
                        // of `--objects` output too, immediately after the tag
                        // object. Annotated tags to commits are reached by the
                        // normal commit walk.
                        val target = Tag.parse(raw.data).objectId
                        if (target !in extraRefObjects &&
                            repository.objectDatabase.readRaw(target).type != ObjectType.COMMIT
                        ) {
                            extraRefObjects[target] = null
                        }
                    }
                    else -> if (id !in extraRefObjects) extraRefObjects[id] = null
                }
            }
        }
        var revisionInput = false
        if (allRefs) {
            starts.addAll(parser.allRefCommits())
            addNonCommitRefObjects("refs/")
            revisionInput = true
        }
        if (branches) {
            starts.addAll(parser.refCommits("refs/heads/"))
            addNonCommitRefObjects("refs/heads/")
            revisionInput = true
        }
        if (tags) {
            starts.addAll(parser.refCommits("refs/tags/"))
            addNonCommitRefObjects("refs/tags/")
            revisionInput = true
        }
        if (remotes) {
            starts.addAll(parser.refCommits("refs/remotes/"))
            addNonCommitRefObjects("refs/remotes/")
            revisionInput = true
        }

        for ((spec, negated) in revisionSpecs) {
            revisionInput = true
            when {
                isRevisionRange(parser, spec) -> {
                    val range = try {
                        parser.resolveRange(spec)
                    } catch (exception: IllegalArgumentException) {
                        throw CliFailure("unknown revision: $spec (${exception.message})")
                    }
                    if (range.symmetric) {
                        val left = resolveCommitRevision(parser, range.fromExclusive!!, spec)
                        val right = resolveCommitRevision(parser, range.toInclusive, spec)
                        val bases = MergeBase.findBest(repository, left, right)
                        if (negated) {
                            exclusions.add(left)
                            exclusions.add(right)
                            starts.addAll(bases)
                        } else {
                            starts.add(left)
                            starts.add(right)
                            exclusions.addAll(bases)
                        }
                    } else {
                        range.fromExclusive?.let {
                            val from = resolveCommitRevision(parser, it, spec)
                            if (negated) starts.add(from) else exclusions.add(from)
                        }
                        val to = resolveCommitRevision(parser, range.toInclusive, spec)
                        if (negated) exclusions.add(to) else starts.add(to)
                    }
                }
                spec.endsWith("^@") || spec.endsWith("^!") -> {
                    val set = try {
                        parser.resolveRevisionSet(spec)
                    } catch (exception: IllegalArgumentException) {
                        throw CliFailure("unknown revision: $spec (${exception.message})")
                    }
                    val includes = if (negated) set.excludes else set.includes
                    val excludes = if (negated) set.includes else set.excludes
                    for (id in includes) starts.add(resolveCommitRevision(parser, id, spec))
                    for (id in excludes) exclusions.add(resolveCommitRevision(parser, id, spec))
                }
                spec.startsWith("^") -> {
                    val id = try {
                        parser.resolveExclusion(spec)
                    } catch (exception: IllegalArgumentException) {
                        throw CliFailure("unknown revision: $spec (${exception.message})")
                    }
                    val commit = resolveCommitRevision(parser, id, spec)
                    if (negated) starts.add(commit) else exclusions.add(commit)
                }
                else -> {
                    val id = try {
                        parser.resolve(spec)
                    } catch (exception: IllegalArgumentException) {
                        throw CliFailure("unknown revision: $spec (${exception.message})")
                    }
                    if (repository.objectDatabase.readRaw(id).type == ObjectType.TAG) {
                        tagObjectLines.add(
                            id to spec.removePrefix("refs/tags/")
                        )
                    }
                    val commit = try {
                        parser.peelToCommit(id, spec)
                    } catch (_: IllegalArgumentException) {
                        // Git treats a blob or tree revision as an empty history.
                        continue
                    }
                    if (negated) exclusions.add(commit) else starts.add(commit)
                }
            }
        }

        if (!revisionInput) usageFailure("rev-list", exitCode = 129)
        if (starts.isEmpty() && extraRefObjects.isEmpty() && tagObjectLines.isEmpty()) {
            if (countOnly) out.line("0")
            return 0
        }

        val walk = RevWalk(repository)
        val sorts = mutableListOf<RevSort>()
        when {
            topoOrder -> sorts.add(RevSort.TOPO)
            authorDateOrder -> sorts.add(RevSort.AUTHOR_DATE_DESC)
            else -> sorts.add(RevSort.COMMIT_TIME_DESC)
        }
        if (firstParent) sorts.add(RevSort.FIRST_PARENT)
        // REVERSE is applied after limiting so `--reverse -n <n>` prints the
        // newest <n> commits in reverse, as Git does.
        walk.sort(*sorts.toTypedArray())
        for (start in starts) walk.markStart(start)
        for (exclusion in exclusions) walk.markUninteresting(exclusion)

        val limit = maxCount ?: Int.MAX_VALUE
        val selected = ArrayList<RevCommit>()
        while (selected.size < limit) {
            val commit = walk.next() ?: break
            val parentCount = commit.commit.parents.size
            if (onlyMerges && parentCount < 2) continue
            if (noMerges && parentCount > 1) continue
            if (pathspecs.isNotEmpty() &&
                !commitMatchesPathspecs(repository, commit, pathspecs)
            ) {
                continue
            }
            selected.add(commit)
        }
        if (selected.isEmpty() && extraRefObjects.isEmpty() && tagObjectLines.isEmpty()) {
            if (countOnly) out.line("0")
            return 0
        }

        val abbrev = when {
            !abbrevRequested -> null
            abbrevLength != null -> abbrevLength
            else -> configuredAbbrev(repository)
        }
        fun formatId(id: ObjectId): String =
            if (abbrev == null) id.name() else abbreviate(repository, id, abbrev)

        val ordered = if (reverse) selected.asReversed() else selected
        val boundaryCommits = LinkedHashSet<ObjectId>()
        if (boundary) {
            val uninteresting = walk.uninterestingCommits()
            for (commit in ordered) {
                val parents = if (firstParent) {
                    listOfNotNull(commit.commit.parents.firstOrNull())
                } else {
                    commit.commit.parents
                }
                for (parent in parents) {
                    if (parent in uninteresting) boundaryCommits.add(parent)
                }
            }
        }

        val objectLines = mutableListOf<String>()
        if (objectsMode) {
            val seen = HashSet<ObjectId>()
            for ((id, name) in tagObjectLines) {
                if (seen.add(id)) objectLines.add("${id.name()} $name")
            }
            // Non-commit refs (lightweight tags to trees/blobs, annotated tag
            // objects, custom refs) are emitted before commit trees. Git walks
            // refs in sorted order, then queues each commit's root tree.
            for ((id, name) in extraRefObjects) {
                if (name != null) {
                    if (seen.add(id)) objectLines.add("${id.name()} $name")
                    continue
                }
                when (repository.objectDatabase.readRaw(id).type) {
                    ObjectType.TREE -> collectTreeObjectLines(
                        repository,
                        id,
                        "",
                        pathspecs,
                        seen,
                        objectLines
                    )
                    else -> if (seen.add(id)) objectLines.add("${id.name()} ")
                }
            }
            for (commit in ordered) {
                collectTreeObjectLines(
                    repository,
                    commit.commit.tree,
                    "",
                    pathspecs,
                    seen,
                    objectLines
                )
            }
        }

        var lineCount = selected.size
        if (boundary) lineCount += boundaryCommits.size
        if (objectsMode) lineCount += objectLines.size
        if (countOnly) {
            out.line(lineCount.toString())
            return 0
        }

        val commitLines = ordered.map { commit ->
            buildString {
                append(formatId(commit.id))
                if (showParents) {
                    for (parent in commit.commit.parents) {
                        append(' ')
                        append(parent.name())
                    }
                }
            }
        }
        val boundaryLines = boundaryCommits.map { "-${formatId(it)}" }

        if (objectsEdge) {
            // Git writes objects-edge boundary commits before the interesting
            // commits, regardless of --reverse.
            for (line in boundaryLines) out.line(line)
            for (line in commitLines) out.line(line)
        } else if (reverse && boundary) {
            // Boundary commits are the tail of the forward stream, so reversing
            // places them first.
            for (line in boundaryLines) out.line(line)
            for (line in commitLines) out.line(line)
        } else {
            for (line in commitLines) out.line(line)
            if (boundary) for (line in boundaryLines) out.line(line)
        }
        for (line in objectLines) out.line(line)
        return 0
    }

    /**
     * Appends the `rev-list --objects` lines for [treeId] to [result].
     *
     * Objects are emitted depth-first in tree order, a tree before its
     * children, and only the first occurrence of each object id is kept.
     * With [pathspecs], only trees on the way to a selected path and the
     * selected blobs are included. Returns true when the tree contains a
     * selected path.
     */
    private fun collectTreeObjectLines(
        repository: Repository,
        treeId: ObjectId,
        path: String,
        pathspecs: List<Pathspec>,
        seen: MutableSet<ObjectId>,
        result: MutableList<String>
    ): Boolean {
        val raw = repository.objectDatabase.readRaw(treeId)
        if (raw.type != ObjectType.TREE) {
            throw CliFailure("object ${treeId.name()} is a ${raw.type.label}, not a tree")
        }
        val tree = Tree.parse(raw.data)
        var matched = false
        val childLines = ArrayList<String>()
        for (entry in tree.entries) {
            val childPath = if (path.isEmpty()) entry.name else "$path/${entry.name}"
            if (entry.mode.isTree) {
                val subtreeLines = ArrayList<String>()
                val subtreeMatched = collectTreeObjectLines(
                    repository,
                    entry.id,
                    childPath,
                    pathspecs,
                    seen,
                    subtreeLines
                )
                if (subtreeMatched) {
                    matched = true
                    if (seen.add(entry.id)) {
                        childLines.add("${entry.id.name()} $childPath")
                    }
                    childLines.addAll(subtreeLines)
                }
            } else if (pathspecs.isEmpty() ||
                Pathspec.matchesAny(childPath, pathspecs)
            ) {
                matched = true
                if (seen.add(entry.id)) {
                    childLines.add("${entry.id.name()} $childPath")
                }
            }
        }
        val include = (path.isEmpty() && pathspecs.isEmpty()) || matched
        if (include) {
            if (seen.add(treeId)) result.add("${treeId.name()} $path")
            result.addAll(childLines)
        }
        return include
    }

    private fun parseAbbrevLength(value: String): Int {
        val length = value.toIntOrNull()
            ?: throw CliFailure("invalid abbrev length: $value")
        if (length < 0) throw CliFailure("abbrev length must not be negative: $value")
        return if (length == 0) 7 else length
    }

    private fun configuredAbbrev(repository: Repository): Int {
        val value = repository.config.getString("core", null, "abbrev") ?: return 7
        val length = value.toIntOrNull() ?: return 7
        return if (length in 4..ObjectId.HEX_CHARS) length else 7
    }

    private fun commandDiff(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var cached = false
        var stat = false
        var nameOnly = false
        var nameStatus = false
        var exitCode = false
        var quiet = false
        var contextLines = 3
        var minimumRenameScore: Int? = null
        var noRenames = false
        val beforeTerminator = mutableListOf<String>()
        val afterTerminator = mutableListOf<String>()
        var after = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (after) {
                afterTerminator.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> after = true
                argument == "--cached" || argument == "--staged" -> cached = true
                argument == "--stat" -> stat = true
                argument == "--name-only" -> nameOnly = true
                argument == "--name-status" -> nameStatus = true
                argument == "--exit-code" -> exitCode = true
                argument == "--quiet" -> quiet = true
                argument == "--no-color" -> Unit
                argument == "-M" || argument == "--find-renames" ->
                    minimumRenameScore = 50
                argument.startsWith("-M") && argument.length > 2 -> {
                    minimumRenameScore = argument.substring(2).toIntOrNull()
                        ?.takeIf { it in 0..100 }
                        ?: throw CliFailure("invalid rename score")
                }
                argument.startsWith("--find-renames=") -> {
                    minimumRenameScore = argument.substringAfter('=').toIntOrNull()
                        ?.takeIf { it in 0..100 }
                        ?: throw CliFailure("invalid rename score")
                }
                argument == "--no-renames" -> noRenames = true
                argument == "-U" -> {
                    contextLines = parseContextLines(
                        requiredOptionValue(args, index, argument)
                    )
                    index++
                }
                argument.startsWith("-U") && argument.length > 2 ->
                    contextLines = parseContextLines(argument.substring(2))
                argument == "--unified" -> {
                    contextLines = parseContextLines(
                        requiredOptionValue(args, index, argument)
                    )
                    index++
                }
                argument.startsWith("--unified=") ->
                    contextLines = parseContextLines(argument.substringAfter('='))
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("diff")
                argument.startsWith("-") -> unknownOption("diff", argument)
                else -> beforeTerminator.add(argument)
            }
            index++
        }

        // `diff --cached` reads only the index and HEAD, so it works in a bare
        // repository and from inside `.git`; an ordinary diff needs the worktree.
        val repository = if (cached) {
            openRepository(host, workDir, gitDirOption)
        } else {
            openWorkTreeRepository(host, workDir, gitDirOption)
        }
        val parser = RevisionParser(repository)
        val prefix = invocationPrefix(host, workDir, repository)
        val revisionSpecs = mutableListOf<String>()
        val pathSpecs = mutableListOf<String>()
        for (argument in beforeTerminator) {
            if (revisionSpecs.size >= 2) {
                pathSpecs.add(argument)
            } else if (isRevisionRange(parser, argument)) {
                val range = try {
                    parser.resolveRange(argument)
                    true
                } catch (_: IllegalArgumentException) {
                    false
                }
                if (range) {
                    revisionSpecs.add(argument)
                } else if (isExistingPath(repository, prefix, argument)) {
                    // `a..txt` is an ordinary file name, not a range.
                    pathSpecs.add(argument)
                } else {
                    revisionSpecs.add(argument)
                }
            } else {
                try {
                    parser.resolve(argument)
                    revisionSpecs.add(argument)
                } catch (_: IllegalArgumentException) {
                    val resolvedPath = resolvePathspec(prefix, argument)
                    if (isKnownDiffPath(repository, resolvedPath) ||
                        Pathspec.compile(Pathspec.normalize(resolvedPath)).hasWildcard ||
                        resolvedPath == "."
                    ) {
                        pathSpecs.add(argument)
                    } else {
                        // Let the normal revision error path report the failure;
                        // silently treating a bad revision as a non-matching
                        // pathspec is not what Git does.
                        revisionSpecs.add(argument)
                    }
                }
            }
        }
        pathSpecs.addAll(afterTerminator)

        val pathspecs = compilePathspecs(resolvePathspecs(pathSpecs, prefix))
        val service = DiffService(
            repository,
            minimumScore = minimumRenameScore ?: 50,
            renames = if (noRenames) false else null
        )
        if (!cached && revisionSpecs.isEmpty() && repository.workTree == null) {
            throw CliFailure("this operation must be run in a work tree")
        }
        if (!cached && revisionSpecs.size == 1 &&
            !isRevisionRange(parser, revisionSpecs.single()) && repository.workTree == null
        ) {
            throw CliFailure("this operation must be run in a work tree")
        }
        val entries = when {
            cached -> {
                when (revisionSpecs.size) {
                    0 -> service.headToIndex(pathspecs)
                    1 -> {
                        val spec = revisionSpecs.single()
                        if (isRevisionRange(parser, spec)) {
                            throw CliFailure(
                                "--cached with a revision range is not supported: $spec",
                                exitCode = 129,
                                prefix = "error"
                            )
                        }
                        service.commitToIndex(
                            resolveCommitRevision(parser, spec, spec),
                            pathspecs
                        )
                    }
                    else -> throw CliFailure(
                        "--cached accepts at most one revision",
                        exitCode = 129,
                        prefix = "error"
                    )
                }
            }
            revisionSpecs.isEmpty() -> service.indexToWorktree(pathspecs)
            revisionSpecs.size == 1 -> {
                val spec = revisionSpecs.single()
                if (isRevisionRange(parser, spec)) {
                    val range = resolveDiffRange(parser, spec)
                    if (range.symmetric) {
                        val left = resolveCommitRevision(
                            parser,
                            range.fromExclusive!!,
                            spec
                        )
                        val right = resolveCommitRevision(parser, range.toInclusive, spec)
                        val bases = MergeBase.findBestInTraversalOrder(
                            repository,
                            left,
                            right
                        )
                        if (bases.isEmpty()) {
                            throw CliFailure("'$spec': no merge base")
                        }
                        service.commitToCommit(bases.first(), right, pathspecs)
                    } else {
                        service.commitToCommit(
                            resolveCommitRevision(parser, range.fromExclusive!!, spec),
                            resolveCommitRevision(parser, range.toInclusive, spec),
                            pathspecs
                        )
                    }
                } else {
                    service.commitToWorktree(
                        resolveCommitRevision(parser, spec, spec),
                        pathspecs
                    )
                }
            }
            revisionSpecs.size == 2 -> {
                if (isRevisionRange(parser, revisionSpecs[0]) ||
                    isRevisionRange(parser, revisionSpecs[1])
                ) {
                    throw CliFailure("a revision range cannot be combined with another revision")
                }
                service.commitToCommit(
                    resolveCommitRevision(parser, revisionSpecs[0], revisionSpecs[0]),
                    resolveCommitRevision(parser, revisionSpecs[1], revisionSpecs[1]),
                    pathspecs
                )
            }
            else -> throw CliFailure("too many revisions")
        }

        val quotePaths = repository.config.getBoolean("core", null, "quotepath") ?: true
        val formatter = UnifiedDiffFormatter(
            UnifiedDiffOptions(
                contextLines = contextLines,
                nameOnly = nameOnly,
                nameStatus = nameStatus,
                stat = stat,
                quotePaths = quotePaths,
                abbreviationLength = configuredAbbrev(repository),
                objectReader = repository.objectDatabase
            )
        )
        // `--quiet` suppresses all output and, like `--exit-code`, reports a
        // difference through the exit status. When both are given the quiet
        // behavior for output wins while the exit status stays 1.
        if (!quiet) out.bytes(formatter.format(entries))
        return if ((exitCode || quiet) && entries.isNotEmpty()) 1 else 0
    }

    private fun commandShow(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var stat = false
        var nameOnly = false
        var nameStatus = false
        var noPatch = false
        var maxCount: Int? = null
        var pretty: LogPretty? = null
        var dateStyle: LogDateStyle? = null
        var contextLines = 3
        val revisions = mutableListOf<String>()
        val pathSpecs = mutableListOf<String>()
        var after = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (after) {
                pathSpecs.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> after = true
                argument == "--stat" -> stat = true
                argument == "--name-only" -> {
                    if (noPatch) throw showDiffOptionConflict()
                    nameOnly = true
                    nameStatus = false
                }
                argument == "--name-status" -> {
                    if (noPatch) throw showDiffOptionConflict()
                    nameStatus = true
                    nameOnly = false
                }
                argument == "--no-color" -> Unit
                argument == "-s" || argument == "--no-patch" -> {
                    noPatch = true
                    stat = false
                    nameOnly = false
                    nameStatus = false
                }
                argument == "-p" || argument == "--patch" || argument == "-u" ->
                    noPatch = false
                argument == "--oneline" -> pretty = LogPretty.Oneline(fullHash = false)
                argument == "-U" -> {
                    contextLines = parseContextLines(
                        requiredOptionValue(args, index, argument)
                    )
                    index++
                }
                argument.startsWith("-U") && argument.length > 2 ->
                    contextLines = parseContextLines(argument.substring(2))
                argument == "--unified" -> {
                    contextLines = parseContextLines(
                        requiredOptionValue(args, index, argument)
                    )
                    index++
                }
                argument.startsWith("--unified=") ->
                    contextLines = parseContextLines(argument.substringAfter('='))
                argument == "--format" -> {
                    pretty = parsePrettyValue(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--format=") ->
                    pretty = parsePrettyValue(argument.substringAfter('='))
                argument.startsWith("--pretty=") ->
                    pretty = parsePrettyValue(argument.substringAfter("--pretty="))
                argument == "--date" -> {
                    dateStyle = parseDateStyle(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--date=") ->
                    dateStyle = parseDateStyle(argument.substringAfter("--date="))
                argument == "-n" -> {
                    maxCount = parseCount(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("-n") && argument.length > 2 ->
                    maxCount = parseCount(argument.substring(2))
                argument == "--max-count" -> {
                    maxCount = parseCount(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--max-count=") ->
                    maxCount = parseCount(argument.substringAfter('='))
                argument.startsWith("-") && argument.length > 1 &&
                    argument.substring(1).all { it.isDigit() } ->
                    maxCount = parseCount(argument.substring(1))
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("show")
                argument.startsWith("-") -> unknownOption("show", argument)
                else -> revisions.add(argument)
            }
            index++
        }
        if (revisions.isEmpty()) revisions.add("HEAD")

        val repository = openRepository(host, workDir, gitDirOption)
        val parser = RevisionParser(repository)
        val prefix = invocationPrefix(host, workDir, repository)
        val pathspecs = compilePathspecs(resolvePathspecs(pathSpecs, prefix))
        val quotePaths = repository.config.getBoolean("core", null, "quotepath") ?: true
        val diffDisplay = when {
            nameStatus -> DiffDisplay.NAME_STATUS
            nameOnly -> DiffDisplay.NAME_ONLY
            stat -> DiffDisplay.STAT
            noPatch -> DiffDisplay.NONE
            else -> DiffDisplay.PATCH
        }
        val service = DiffService(repository)
        val formatter = UnifiedDiffFormatter(
            UnifiedDiffOptions(
                contextLines = contextLines,
                nameOnly = diffDisplay == DiffDisplay.NAME_ONLY,
                nameStatus = diffDisplay == DiffDisplay.NAME_STATUS,
                stat = diffDisplay == DiffDisplay.STAT,
                quotePaths = quotePaths
            )
        )
        val prettySpec = pretty ?: LogPretty.Preset("medium")
        val decorations = RefDecorations(repository)
        val nowEpochSeconds = host.currentEpochSeconds()
        val localOffsetMinutes = host.currentOffsetMinutes()

        fun printCommit(objectId: ObjectId, commit: Commit) {
            val revCommit = RevCommit(objectId, commit)
            val merge = commit.parents.size > 1
            val entries = when {
                diffDisplay == DiffDisplay.NONE -> emptyList()
                merge && diffDisplay != DiffDisplay.STAT -> emptyList()
                else -> service.commitToParent(objectId, pathspecs)
            }
            val diffOutput = if (diffDisplay == DiffDisplay.NONE) {
                ByteArray(0)
            } else {
                formatter.format(entries)
            }
            when (prettySpec) {
                is LogPretty.Oneline -> {
                    val hash = if (prettySpec.fullHash) {
                        objectId.name()
                    } else {
                        abbreviate(repository, objectId, 7)
                    }
                    out.line("$hash ${displaySubject(commit.message)}")
                    if (diffDisplay != DiffDisplay.NONE) {
                        if (diffOutput.isNotEmpty()) {
                            if (merge) out.line()
                            out.bytes(diffOutput)
                        } else if (merge && diffDisplay != DiffDisplay.STAT) {
                            out.line()
                        }
                    }
                }
                is LogPretty.Format -> {
                    out.text(
                        formatCommit(
                            repository,
                            revCommit,
                            prettySpec.text,
                            dateStyle,
                            decorations,
                            nowEpochSeconds,
                            localOffsetMinutes
                        )
                    )
                    if (prettySpec.terminator) out.text("\n")
                    if (diffDisplay != DiffDisplay.NONE) {
                        if (diffOutput.isNotEmpty()) {
                            out.text("\n")
                            out.bytes(diffOutput)
                        } else if (merge) {
                            out.text("\n")
                        }
                    }
                }
                is LogPretty.Preset -> {
                    printPrettyCommit(
                        out,
                        repository,
                        revCommit,
                        prettySpec.name,
                        dateStyle,
                        decorations,
                        nowEpochSeconds,
                        localOffsetMinutes
                    )
                    if (diffDisplay != DiffDisplay.NONE) {
                        if (diffOutput.isNotEmpty()) {
                            if (prettySpec.blankBeforeDiff) out.line()
                            out.bytes(diffOutput)
                        } else if (merge) {
                            out.line()
                        }
                    }
                }
            }
        }

        if (maxCount != null) {
            val starts = LinkedHashSet<ObjectId>()
            val exclusions = LinkedHashSet<ObjectId>()
            for (spec in revisions) {
                when {
                    isRevisionRange(parser, spec) -> {
                        val range = try {
                            parser.resolveRange(spec)
                        } catch (exception: IllegalArgumentException) {
                            throw CliFailure("unknown revision: $spec (${exception.message})")
                        }
                        if (range.symmetric) {
                            val left = resolveCommitRevision(
                                parser,
                                range.fromExclusive!!,
                                spec
                            )
                            val right = resolveCommitRevision(
                                parser,
                                range.toInclusive,
                                spec
                            )
                            starts.add(left)
                            starts.add(right)
                            exclusions.addAll(MergeBase.findBest(repository, left, right))
                        } else {
                            range.fromExclusive?.let {
                                exclusions.add(resolveCommitRevision(parser, it, spec))
                            }
                            starts.add(resolveCommitRevision(parser, range.toInclusive, spec))
                        }
                    }
                    spec.startsWith("^") -> {
                        val id = try {
                            parser.resolveExclusion(spec)
                        } catch (exception: IllegalArgumentException) {
                            throw CliFailure("unknown revision: $spec (${exception.message})")
                        }
                        exclusions.add(resolveCommitRevision(parser, id, spec))
                    }
                    else -> {
                        val id = try {
                            parser.resolve(spec)
                        } catch (exception: IllegalArgumentException) {
                            throw CliFailure("unknown revision: $spec (${exception.message})")
                        }
                        val commitId = try {
                            parser.peelToCommit(id, spec)
                        } catch (_: IllegalArgumentException) {
                            continue
                        }
                        starts.add(commitId)
                    }
                }
            }
            if (starts.isEmpty()) return 0
            val walk = RevWalk(repository)
            for (start in starts) walk.markStart(start)
            for (exclusion in exclusions) walk.markUninteresting(exclusion)
            walk.sort(RevSort.COMMIT_TIME_DESC)
            val limit = maxCount!!
            var printed = 0
            while (printed < limit) {
                val next = walk.next() ?: break
                if (printed > 0 && prettySpec is LogPretty.Preset) out.line()
                printCommit(next.id, next.commit)
                printed++
            }
            return 0
        }

        for ((specIndex, spec) in revisions.withIndex()) {
            if (specIndex > 0) out.line()
            if (isRevisionRange(parser, spec)) {
                throw CliFailure("show requires a single revision, not a range: $spec")
            }
            var objectId = try {
                parser.resolve(spec)
            } catch (exception: IllegalArgumentException) {
                throw CliFailure("unknown revision: $spec (${exception.message})")
            }
            var raw = repository.objectDatabase.readRaw(objectId)
            while (raw.type == ObjectType.TAG) {
                val tag = Tag.parse(raw.data)
                val style = when (prettySpec) {
                    is LogPretty.Oneline -> ShowTagStyle.ONELINE
                    is LogPretty.Format -> ShowTagStyle.FORMAT
                    is LogPretty.Preset -> {
                        if (prettySpec.name == "medium") {
                            ShowTagStyle.DEFAULT
                        } else {
                            ShowTagStyle.FORMAT
                        }
                    }
                }
                printShowTagHeader(out, tag, style)
                objectId = tag.objectId
                raw = repository.objectDatabase.readRaw(objectId)
            }

            when (raw.type) {
                ObjectType.COMMIT -> {
                    val commit = Commit.parse(raw.data)
                    printCommit(objectId, commit)
                }
                ObjectType.TREE -> printShowTree(out, raw, spec, quotePaths)
                ObjectType.BLOB -> out.bytes(raw.data)
                ObjectType.TAG -> Unit
            }
        }
        return 0
    }

    private fun printShowTagHeader(out: Output, tag: Tag, style: ShowTagStyle) {
        out.line("tag ${tag.tagName}")
        if (style != ShowTagStyle.ONELINE) {
            tag.tagger?.let { tagger ->
                out.line("Tagger: ${tagger.name} <${tagger.email}>")
                if (style == ShowTagStyle.DEFAULT) {
                    out.line(
                        "Date:   " + GitDate.formatDefault(
                            tagger.whenSeconds,
                            tagger.tzOffsetMinutes
                        )
                    )
                }
            }
        }
        out.line()
        val message = tag.message.trimEnd('\n')
        if (message.isNotEmpty()) {
            for (line in message.split('\n')) out.line(line)
        }
        if (style == ShowTagStyle.DEFAULT) out.line()
    }

    private fun printShowTree(
        out: Output,
        raw: RawObject,
        displayName: String,
        quotePaths: Boolean
    ) {
        out.line("tree $displayName")
        out.line()
        val tree = Tree.parse(raw.data)
        for (entry in tree.entries) {
            out.bytes(quotePathBytes(entry.nameBytes, quotePaths))
            if (entry.mode.isTree) out.text("/")
            out.line()
        }
    }

    private fun showDiffOptionConflict(): CliFailure = CliFailure(
        "options '--name-only', '--name-status', '--check', and '-s' cannot be used together"
    )

    private fun parseContextLines(value: String): Int {
        val count = value.toIntOrNull()
            ?: throw CliFailure("invalid context length: $value", exitCode = 129, prefix = "error")
        if (count < 0) {
            throw CliFailure(
                "context length must not be negative: $value",
                exitCode = 129,
                prefix = "error"
            )
        }
        return count
    }

    /**
     * True when [spec] is a range expression rather than revision syntax that
     * happens to contain `..` inside a `:<path>` suffix.
     */
    private fun isRevisionRange(parser: RevisionParser, spec: String): Boolean {
        if (!parser.isRange(spec)) return false
        val range = spec.indexOf("..")
        val colon = spec.indexOf(':')
        return colon < 0 || colon > range
    }

    /**
     * True when [spec] names an existing worktree, index or HEAD-tree path (or
     * a wildcard pathspec). Used to disambiguate `a..txt` from a range.
     */
    private fun isExistingPath(
        repository: Repository,
        prefix: String,
        spec: String
    ): Boolean {
        val resolved = try {
            resolvePathspec(prefix, spec)
        } catch (_: Exception) {
            return false
        }
        if (isKnownDiffPath(repository, resolved)) return true
        return try {
            Pathspec.compile(Pathspec.normalize(resolved)).hasWildcard
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Rejects an argument that names both a revision and a path, matching Git's
     * requirement to separate paths from revisions with `--`.
     */
    private fun ambiguousArgument(spec: String): CliFailure = CliFailure(
        "ambiguous argument '$spec': both revision and filename\n" +
            "Use '--' to separate paths from revisions, like this:\n" +
            "'git <command> [<revision>...] -- [<file>...]'"
    )

    private fun commitMatchesPathspecs(
        repository: Repository,
        revCommit: RevCommit,
        pathspecs: List<Pathspec>
    ): Boolean {
        val parentItems = revCommit.commit.parents.firstOrNull()?.let {
            treeItemsForCommit(repository, it)
        } ?: emptyMap()
        val items = treeItemsForCommit(repository, revCommit.id)
        val changed = LinkedHashSet<String>()
        changed.addAll(parentItems.keys)
        changed.addAll(items.keys)
        return changed.any { path ->
            val old = parentItems[path]
            val new = items[path]
            val differs = old == null || new == null ||
                old.mode != new.mode || old.id != new.id
            differs && Pathspec.matchesAny(path, pathspecs)
        }
    }

    private fun resolveDiffRange(parser: RevisionParser, spec: String): RevisionRange {
        val range = try {
            parser.resolveRange(spec)
        } catch (exception: IllegalArgumentException) {
            throw CliFailure("unknown revision: $spec (${exception.message})")
        }
        if (range.fromExclusive == null) {
            throw CliFailure("revision range is missing its left endpoint: $spec")
        }
        return range
    }

    private fun compilePathspecs(values: List<String>): List<Pathspec> =
        values.map { Pathspec.compile(Pathspec.normalize(it)) }

    /**
     * Distinguishes a failed revision argument from a pathspec. Git reports an
     * error for a name that is neither a revision nor a tracked/working-tree
     * path; silently diffing nothing would hide typos.
     */
    private fun isKnownDiffPath(repository: Repository, path: String): Boolean {
        if (path.isEmpty() || path == ".") return true
        val normalized = try {
            Pathspec.normalize(path)
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (normalized.isEmpty()) return true
        val literal = Pathspec.compile(normalized).literalPath
        val workTree = repository.workTree
        if (workTree != null && workTree.exists(literal)) return true

        val index = repository.indexFile.read()
        if (index.entries.any {
                it.path == literal || it.path.startsWith("$literal/")
            }
        ) {
            return true
        }

        val head = repository.headCommitId() ?: return false
        val raw = repository.objectDatabase.readRaw(head)
        if (raw.type != ObjectType.COMMIT) return false
        val tree = Commit.parse(raw.data).tree
        return TreeFlattener(repository.objectDatabase).flatten(tree).any {
            it.path == literal || it.path.startsWith("$literal/")
        }
    }

    private fun resolveCommitRevision(
        parser: RevisionParser,
        spec: String,
        display: String
    ): ObjectId {
        return try {
            parser.resolveCommit(spec)
        } catch (exception: IllegalArgumentException) {
            throw CliFailure("unknown revision: $display (${exception.message})")
        }
    }

    private fun resolveCommitRevision(
        parser: RevisionParser,
        id: ObjectId,
        display: String
    ): ObjectId {
        return try {
            parser.peelToCommit(id, display)
        } catch (exception: IllegalArgumentException) {
            throw CliFailure("unknown revision: $display (${exception.message})")
        }
    }

    private fun commandStatus(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var format = StatusFormat.LONG
        var explicitLong = false
        var zeroTerminated = false
        var showBranch = false
        var untrackedMode = UntrackedFilesMode.NORMAL
        var ignoredMode = IgnoredFilesMode.NO
        var afterTerminator = false
        val rawPathspecs = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                rawPathspecs.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--porcelain" -> format = StatusFormat.PORCELAIN
                argument.startsWith("--porcelain=") -> {
                    format = when (val version = argument.substringAfter('=')) {
                        "1", "v1" -> StatusFormat.PORCELAIN
                        "2", "v2" -> StatusFormat.PORCELAIN_V2
                        else -> throw CliFailure("unsupported porcelain version: $version")
                    }
                }
                argument == "-s" || argument == "--short" -> format = StatusFormat.SHORT
                argument == "--long" -> {
                    format = StatusFormat.LONG
                    explicitLong = true
                }
                argument == "-z" -> zeroTerminated = true
                argument == "-b" || argument == "--branch" -> showBranch = true
                // The argument is optional and this spelling (without '=')
                // means "all", matching git.
                argument == "--untracked-files" -> untrackedMode = UntrackedFilesMode.ALL
                argument.startsWith("--untracked-files=") ->
                    untrackedMode = parseUntrackedMode(argument.substringAfter('='))
                argument == "-uno" -> untrackedMode = UntrackedFilesMode.NO
                argument == "-unormal" -> untrackedMode = UntrackedFilesMode.NORMAL
                argument == "-u" || argument == "-uall" ->
                    untrackedMode = UntrackedFilesMode.ALL
                argument == "--ignored" -> ignoredMode = IgnoredFilesMode.TRADITIONAL
                argument.startsWith("--ignored=") -> {
                    val value = argument.substringAfter('=')
                    ignoredMode = IgnoredFilesMode.parse(value)
                        ?: throw CliFailure("invalid ignored mode: $value")
                }
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("status")
                argument.startsWith("--") -> unknownOption("status", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            's' -> format = StatusFormat.SHORT
                            'b' -> showBranch = true
                            'z' -> zeroTerminated = true
                            'u' -> untrackedMode = UntrackedFilesMode.ALL
                            else -> unknownOption("status", "-$flag")
                        }
                    }
                }
                else -> rawPathspecs.add(argument)
            }
            index++
        }
        if (explicitLong && zeroTerminated) {
            throw CliFailure("options '--long' and '-z' cannot be used together")
        }
        // `-z` always uses porcelain's root-relative paths, regardless of
        // option order, but an explicit `--porcelain=v2` stays v2.
        if (zeroTerminated && format != StatusFormat.PORCELAIN_V2) {
            format = StatusFormat.PORCELAIN
        }
        for (pathspec in rawPathspecs) {
            if (pathspec.startsWith(":")) {
                throw CliFailure("pathspec magic is not supported yet: $pathspec")
            }
        }

        val repository = openWorkTreeRepository(host, workDir, gitDirOption)
        val prefix = invocationPrefix(host, workDir, repository)
        val prefixBytes = prefix.encodeToByteArray()
        val pathspecs = if (rawPathspecs.isEmpty()) {
            emptyList()
        } else {
            resolvePathspecs(rawPathspecs, prefix).map { Pathspec.compile(it) }.distinct()
        }
        val status = StatusService(repository).compute(
            untrackedMode,
            pathspecs,
            trackUpstream = format == StatusFormat.LONG || showBranch,
            ignoredFiles = ignoredMode
        )
        val quotePaths = repository.config.getBoolean("core", null, "quotepath") ?: true
        // StatusEntry keeps paths as lossy Strings; recover the original bytes
        // from the index and HEAD tree where possible so output does not
        // corrupt non-UTF-8 names.
        val rawPath = statusRawPathResolver(repository)

        if (format == StatusFormat.PORCELAIN_V2) {
            printPorcelainV2(
                out,
                status,
                showBranch,
                zeroTerminated,
                quotePaths,
                prefixBytes,
                rawPath
            )
            return 0
        }

        if (format != StatusFormat.LONG) {
            if (showBranch) {
                writeStatusRecord(
                    out,
                    "## ${porcelainBranchHeader(status, repository)}".encodeToByteArray(),
                    null,
                    zeroTerminated,
                    quotePaths,
                    quoteSpaces = false
                )
            }
            for (entry in status.entries) {
                val newPathRaw = rawPath(entry.path)
                val path = if (format == StatusFormat.PORCELAIN) {
                    newPathRaw
                } else {
                    displayStatusPathBytes(newPathRaw, prefixBytes)
                }
                val code = "${entry.indexStatus}${entry.workTreeStatus} ".encodeToByteArray()
                val oldPath = entry.oldPath
                if (oldPath == null) {
                    writeStatusRecord(
                        out,
                        code,
                        path,
                        zeroTerminated,
                        quotePaths,
                        quoteSpaces = true
                    )
                    continue
                }
                val oldPathRaw = rawPath(oldPath)
                val oldBytes = if (format == StatusFormat.PORCELAIN) {
                    oldPathRaw
                } else {
                    displayStatusPathBytes(oldPathRaw, prefixBytes)
                }
                if (zeroTerminated) {
                    // Git writes the new path first, then the original path.
                    out.bytes(code)
                    out.bytes(path)
                    out.bytes(byteArrayOf(0))
                    out.bytes(oldBytes)
                    out.bytes(byteArrayOf(0))
                } else {
                    // v1 spells a rename `old -> new`; with -z the selected
                    // (new) path comes first and the original path follows.
                    out.bytes(code)
                    out.bytes(quoteStatusPath(oldBytes, quotePaths))
                    out.text(" -> ")
                    out.bytes(quoteStatusPath(path, quotePaths))
                    out.line()
                }
            }
            return 0
        }

        printLongStatus(out, repository, status, quotePaths, prefixBytes, rawPath)
        return 0
    }

    /**
     * Renders `status --porcelain=v2`.
     *
     * Branch headers are NUL-terminated under `-z`, like every other v2
     * record. Paths are quoted only according to `core.quotePath`; unlike
     * porcelain v1, spaces need no quoting because the path is the last field.
     */
    private fun printPorcelainV2(
        out: Output,
        status: Status,
        showBranch: Boolean,
        zeroTerminated: Boolean,
        quotePaths: Boolean,
        prefixBytes: ByteArray,
        rawPathOf: (String) -> ByteArray
    ) {
        if (showBranch) {
            val branch = status.branch
            val oid = branch.headId?.name() ?: "(initial)"
            writeStatusRecord(
                out,
                "# branch.oid $oid".encodeToByteArray(),
                null,
                zeroTerminated,
                quotePaths,
                quoteSpaces = false
            )
            val head = if (branch.detached) "(detached)" else branch.name ?: "HEAD"
            writeStatusRecord(
                out,
                "# branch.head $head".encodeToByteArray(),
                null,
                zeroTerminated,
                quotePaths,
                quoteSpaces = false
            )
            branch.upstream?.let { upstream ->
                writeStatusRecord(
                    out,
                    "# branch.upstream $upstream".encodeToByteArray(),
                    null,
                    zeroTerminated,
                    quotePaths,
                    quoteSpaces = false
                )
            }
            val ahead = branch.ahead
            val behind = branch.behind
            if (ahead != null && behind != null) {
                writeStatusRecord(
                    out,
                    "# branch.ab +$ahead -$behind".encodeToByteArray(),
                    null,
                    zeroTerminated,
                    quotePaths,
                    quoteSpaces = false
                )
            }
        }

        fun pathBytes(path: String): ByteArray {
            val raw = rawPathOf(path)
            return if (zeroTerminated) {
                raw
            } else {
                displayStatusPathBytes(raw, prefixBytes)
            }
        }

        for (entry in status.entries) {
            if (entry.indexStatus == '!' && entry.workTreeStatus == '!') {
                writeStatusRecord(
                    out,
                    "! ".encodeToByteArray(),
                    pathBytes(entry.path),
                    zeroTerminated,
                    quotePaths,
                    quoteSpaces = false
                )
                continue
            }
            if (entry.isUnmerged) {
                val stages = entry.conflictEntries.associateBy { it.stage }
                val sub = if (entry.conflictEntries.any { it.mode.isGitlink }) {
                    "S..."
                } else {
                    "N..."
                }
                val fields = buildString {
                    append("u ")
                    append(porcelainV2XY(entry))
                    append(' ')
                    append(sub)
                    for (stage in 1..3) {
                        append(' ')
                        append(porcelainV2Mode(stages[stage]?.mode))
                    }
                    append(' ')
                    append(porcelainV2Mode(entry.workTreeMode))
                    for (stage in 1..3) {
                        append(' ')
                        append(porcelainV2Id(stages[stage]?.objectId))
                    }
                    append(' ')
                }.encodeToByteArray()
                writeStatusRecord(
                    out,
                    fields,
                    pathBytes(entry.path),
                    zeroTerminated,
                    quotePaths,
                    quoteSpaces = false
                )
                continue
            }
            if (entry.isUntracked) {
                writeStatusRecord(
                    out,
                    "? ".encodeToByteArray(),
                    pathBytes(entry.path),
                    zeroTerminated,
                    quotePaths,
                    quoteSpaces = false
                )
                continue
            }

            val sub = if (entry.headMode?.isGitlink == true ||
                entry.indexMode?.isGitlink == true ||
                entry.workTreeMode?.isGitlink == true
            ) {
                "S..."
            } else {
                "N..."
            }
            val fields = buildString {
                append(if (entry.oldPath != null) "2 " else "1 ")
                append(porcelainV2XY(entry))
                append(' ')
                append(sub)
                append(' ')
                append(porcelainV2Mode(entry.headMode))
                append(' ')
                append(porcelainV2Mode(entry.indexMode))
                append(' ')
                append(porcelainV2Mode(entry.workTreeMode))
                append(' ')
                append(porcelainV2Id(entry.headId))
                append(' ')
                append(porcelainV2Id(entry.indexId))
                append(' ')
                if (entry.oldPath != null) append("R${entry.similarity ?: 100} ")
            }.encodeToByteArray()
            val newPath = pathBytes(entry.path)
            val oldPath = entry.oldPath
            if (oldPath == null) {
                writeStatusRecord(
                    out,
                    fields,
                    newPath,
                    zeroTerminated,
                    quotePaths,
                    quoteSpaces = false
                )
            } else if (zeroTerminated) {
                out.bytes(fields)
                out.bytes(newPath)
                out.bytes(byteArrayOf(0))
                out.bytes(pathBytes(oldPath))
                out.bytes(byteArrayOf(0))
            } else {
                out.bytes(fields)
                out.bytes(quotePathBytes(newPath, quotePaths))
                out.bytes(byteArrayOf('\t'.code.toByte()))
                out.bytes(quotePathBytes(pathBytes(oldPath), quotePaths))
                out.line()
            }
        }
    }

    /** Porcelain v2 writes `.` for an unmodified column. */
    private fun porcelainV2XY(entry: StatusEntry): String = buildString {
        append(if (entry.indexStatus == ' ') '.' else entry.indexStatus)
        append(if (entry.workTreeStatus == ' ') '.' else entry.workTreeStatus)
    }

    private fun porcelainV2Mode(mode: FileMode?): String =
        if (mode == null) "000000" else mode.toString().padStart(6, '0')

    private fun porcelainV2Id(id: ObjectId?): String = (id ?: ObjectId.ZERO).name()

    private fun commandCheckout(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var createBranch: String? = null
        var resetBranch: String? = null
        var force = false
        var detach = false
        var quiet = false
        var stage: Int? = null
        val beforeTerminator = mutableListOf<String>()
        val afterTerminator = mutableListOf<String>()
        var after = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (after) {
                afterTerminator.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> after = true
                argument == "--force" -> force = true
                argument == "--detach" -> detach = true
                argument == "--quiet" -> quiet = true
                argument == "--ours" -> stage = 2
                argument == "--theirs" -> stage = 3
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("checkout")
                argument.startsWith("--") -> unknownOption("checkout", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    var position = 1
                    while (position < argument.length) {
                        when (val flag = argument[position]) {
                            'f' -> force = true
                            'q' -> quiet = true
                            '2' -> stage = 2
                            '3' -> stage = 3
                            'b', 'B' -> {
                                val remainder = argument.substring(position + 1)
                                val value = if (remainder.isNotEmpty()) {
                                    remainder
                                } else {
                                    args.getOrNull(index + 1)
                                        ?: throw CliFailure("option -$flag requires a value")
                                }
                                if (remainder.isEmpty()) index++
                                if (flag == 'b') createBranch = value else resetBranch = value
                                position = argument.length
                                continue
                            }
                            else -> unknownOption("checkout", "-$flag")
                        }
                        position++
                    }
                }
                else -> beforeTerminator.add(argument)
            }
            index++
        }
        if (createBranch != null && resetBranch != null) {
            throw CliFailure("options '-b' and '-B' cannot be used together")
        }
        if (stage != null && (createBranch != null || resetBranch != null || detach)) {
            throw CliFailure(
                "options '--ours'/'-2' or '--theirs'/'-3' cannot be combined with " +
                    "branch creation or --detach"
            )
        }

        // `checkout --ours <path>` addresses paths without a `--` separator,
        // exactly like Git. With a stage selection every positional argument
        // is a pathspec, not a source tree.
        val stageCheckout = stage != null && !after
        if (after || stageCheckout) {
            if (!stageCheckout && (createBranch != null || resetBranch != null || detach)) {
                throw CliFailure("branch creation and --detach cannot be combined with pathspecs")
            }
            val rawPaths = if (stageCheckout) beforeTerminator else afterTerminator
            if (rawPaths.isEmpty()) {
                throw CliFailure(
                    if (stageCheckout) {
                        "you must specify path(s) to restore"
                    } else {
                        "nothing to checkout (a pathspec is required after --)"
                    }
                )
            }
            if (!stageCheckout && beforeTerminator.size > 1) {
                throw CliFailure("too many arguments for a path checkout")
            }
            if (!stageCheckout && stage != null && beforeTerminator.isNotEmpty()) {
                throw CliFailure(
                    "'--ours' or '--theirs' cannot be used when checking out of a tree"
                )
            }
            val repository = openWorkTreeRepository(host, workDir, gitDirOption)
            val prefix = invocationPrefix(host, workDir, repository)
            val pathspecs = resolvePathspecs(rawPaths, prefix)
            val source = if (stageCheckout) {
                null
            } else {
                beforeTerminator.firstOrNull()?.let { spec ->
                    try {
                        RevisionParser(repository).resolve(spec)
                    } catch (exception: IllegalArgumentException) {
                        throw CliFailure("invalid reference: $spec (${exception.message})")
                    }
                }
            }
            return try {
                CheckoutService(repository).checkoutPaths(pathspecs, source, stage)
                0
            } catch (exception: PathspecNotMatchedException) {
                err.line(
                    "error: pathspec '${exception.pathspec}' did not match any " +
                        "file(s) known to git"
                )
                1
            } catch (exception: WorktreeConflictException) {
                err.text((exception.message ?: "checkout failed") + "\n")
                1
            }
        }

        if (beforeTerminator.size > 1) {
            throw CliFailure("too many arguments")
        }
        val repository = openWorkTreeRepository(host, workDir, gitDirOption)
        val service = CheckoutService(repository)
        val ident = reflogIdentity(host, repository)
        val newBranch = createBranch ?: resetBranch

        if (newBranch != null) {
            if (detach) {
                throw CliFailure("options -b/-B and --detach cannot be used together")
            }
            val result = try {
                service.checkoutBranch(
                    branchName = newBranch,
                    create = true,
                    force = force,
                    startPoint = beforeTerminator.firstOrNull(),
                    resetExisting = resetBranch != null,
                    ident = ident
                )
            } catch (exception: WorktreeConflictException) {
                err.text((exception.message ?: "checkout failed") + "\n")
                return 1
            } catch (exception: IllegalArgumentException) {
                throw CliFailure(exception.message ?: "invalid checkout argument")
            }
            emitCheckoutResult(err, result, quiet)
            return 0
        }

        val target = beforeTerminator.firstOrNull()
            ?: usageFailure("checkout", exitCode = 129)

        if (detach) {
            val commit = resolveBranchOrCommit(repository, target)
            val result = try {
                service.checkoutDetached(commit, force, target, ident)
            } catch (exception: CheckoutUnmergedIndexException) {
                return reportUnmergedIndex(out, err, exception)
            } catch (exception: WorktreeConflictException) {
                err.text((exception.message ?: "checkout failed") + "\n")
                return 1
            }
            emitCheckoutResult(err, result, quiet)
            return 0
        }

        // `git checkout HEAD` (and the `@` alias) does not detach: it checks
        // out the branch HEAD already points at. Only an explicit --detach or
        // a revision expression such as HEAD^{commit} detaches.
        if (target == "HEAD" || target == "@") {
            val result = try {
                val currentBranch = repository.headBranchName()
                if (currentBranch != null) {
                    service.checkoutBranch(
                        branchName = currentBranch,
                        create = false,
                        force = force,
                        startPoint = null,
                        resetExisting = false,
                        ident = ident,
                        writeReflog = false
                    )
                } else {
                    val commit = repository.headCommitId()
                        ?: throw CliFailure("invalid reference: $target")
                    service.checkoutDetached(commit, force, target, ident)
                }
            } catch (exception: CheckoutUnmergedIndexException) {
                return reportUnmergedIndex(out, err, exception)
            } catch (exception: WorktreeConflictException) {
                err.text((exception.message ?: "checkout failed") + "\n")
                return 1
            }
            emitCheckoutResult(err, result, quiet)
            return 0
        }

        val branchRef = "refs/heads/$target"
        val branchExists = repository.refDatabase.resolve(branchRef) != null
        val unbornCurrent = repository.headBranchName() == target &&
            repository.headCommitId() == null
        val result = if (branchExists || unbornCurrent) {
            try {
                service.checkoutBranch(
                    branchName = target,
                    create = false,
                    force = force,
                    startPoint = null,
                    resetExisting = false,
                    ident = ident
                )
            } catch (exception: CheckoutUnmergedIndexException) {
                return reportUnmergedIndex(out, err, exception)
            } catch (exception: WorktreeConflictException) {
                err.text((exception.message ?: "checkout failed") + "\n")
                return 1
            }
        } else {
            val parser = RevisionParser(repository)
            val commit = try {
                parser.resolveCommit(target)
            } catch (_: IllegalArgumentException) {
                // A revision that resolves to a tree is a fatal checkout
                // error, not a pathspec. Git distinguishes trees from blobs
                // (the latter is reported as an unreadable tree).
                val resolved = runCatching { parser.resolve(target) }.getOrNull()
                if (resolved != null) {
                    when (repository.objectDatabase.readRaw(resolved).type) {
                        ObjectType.BLOB -> {
                            err.line("fatal: unable to read tree (${resolved.name()})")
                            return 128
                        }
                        else -> {
                            err.line("fatal: Cannot switch branch to a non-commit '$target'")
                            return 128
                        }
                    }
                }
                err.line("error: pathspec '$target' did not match any file(s) known to git")
                return 1
            }
            try {
                service.checkoutDetached(commit, force, target, ident)
            } catch (exception: CheckoutUnmergedIndexException) {
                return reportUnmergedIndex(out, err, exception)
            } catch (exception: WorktreeConflictException) {
                err.text((exception.message ?: "checkout failed") + "\n")
                return 1
            }
        }
        emitCheckoutResult(err, result, quiet)
        return 0
    }

    /**
     * Reports an unmerged-index refusal the way Git does: one
     * `<path>: needs merge` line per conflicted path on stdout, the actionable
     * error on stderr, and exit status 1.
     */
    private fun reportUnmergedIndex(
        out: Output,
        err: Output,
        exception: CheckoutUnmergedIndexException
    ): Int {
        for (path in exception.paths) out.line("$path: needs merge")
        err.line(exception.message ?: "error: you need to resolve your current index first")
        return 1
    }

    private fun commandSwitch(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var createBranch: String? = null
        var resetBranch: String? = null
        var force = false
        var detach = false
        var quiet = false
        val positional = mutableListOf<String>()
        var after = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (after) {
                positional.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> after = true
                argument == "--create" -> {
                    createBranch = requiredOptionValue(args, index, argument)
                    index++
                }
                argument.startsWith("--create=") ->
                    createBranch = argument.substringAfter('=')
                argument == "-f" || argument == "--force" -> force = true
                argument == "--detach" -> detach = true
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("switch")
                argument.startsWith("--") -> unknownOption("switch", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    var position = 1
                    while (position < argument.length) {
                        when (val flag = argument[position]) {
                            'f' -> force = true
                            'q' -> quiet = true
                            'c', 'C' -> {
                                val remainder = argument.substring(position + 1)
                                val value = if (remainder.isNotEmpty()) {
                                    remainder
                                } else {
                                    args.getOrNull(index + 1)
                                        ?: throw CliFailure("option -$flag requires a value")
                                }
                                if (remainder.isEmpty()) index++
                                if (flag == 'c') createBranch = value else resetBranch = value
                                position = argument.length
                                continue
                            }
                            else -> unknownOption("switch", "-$flag")
                        }
                        position++
                    }
                }
                else -> positional.add(argument)
            }
            index++
        }
        if (createBranch != null && resetBranch != null) {
            throw CliFailure("options '-c' and '-C' cannot be used together")
        }
        if (positional.size > 1) throw CliFailure("too many arguments")

        val repository = openWorkTreeRepository(host, workDir, gitDirOption)
        // `git switch` refuses to move HEAD while a merge is in progress, even
        // with --force.
        if (repository.gitDir.isFile("MERGE_HEAD")) {
            err.text(
                "fatal: cannot switch branch while merging\n" +
                    "Consider \"kgit merge --quit\" or \"kgit worktree add\".\n"
            )
            return 128
        }
        val service = CheckoutService(repository)
        val ident = reflogIdentity(host, repository)
        val newBranch = createBranch ?: resetBranch
        if (newBranch != null) {
            if (detach) {
                throw CliFailure("options -c/-C and --detach cannot be used together")
            }
            val result = try {
                service.checkoutBranch(
                    branchName = newBranch,
                    create = true,
                    force = force,
                    startPoint = positional.firstOrNull(),
                    resetExisting = resetBranch != null,
                    ident = ident
                )
            } catch (exception: CheckoutUnmergedIndexException) {
                return reportUnmergedIndex(out, err, exception)
            } catch (exception: WorktreeConflictException) {
                err.text((exception.message ?: "switch failed") + "\n")
                return 1
            } catch (exception: IllegalArgumentException) {
                throw CliFailure(exception.message ?: "invalid switch argument")
            }
            emitCheckoutResult(err, result, quiet)
            return 0
        }

        val target = positional.firstOrNull()
            ?: usageFailure("switch", exitCode = 129)
        val branchId = repository.refDatabase.resolve("refs/heads/$target")
        val unbornCurrent = repository.headBranchName() == target &&
            repository.headCommitId() == null
        val result = when {
            detach -> {
                val commit = resolveBranchOrCommit(repository, target)
                try {
                    service.checkoutDetached(commit, force, target, ident)
                } catch (exception: CheckoutUnmergedIndexException) {
                    return reportUnmergedIndex(out, err, exception)
                } catch (exception: WorktreeConflictException) {
                    err.text((exception.message ?: "switch failed") + "\n")
                    return 1
                }
            }
            branchId != null || unbornCurrent -> try {
                service.checkoutBranch(
                    branchName = target,
                    create = false,
                    force = force,
                    startPoint = null,
                    resetExisting = false,
                    ident = ident
                )
            } catch (exception: CheckoutUnmergedIndexException) {
                return reportUnmergedIndex(out, err, exception)
            } catch (exception: WorktreeConflictException) {
                err.text((exception.message ?: "switch failed") + "\n")
                return 1
            }
            else -> {
                val commit = try {
                    RevisionParser(repository).resolveCommit(target)
                } catch (_: IllegalArgumentException) {
                    throw CliFailure("invalid reference: $target")
                }
                throw CliFailure(
                    "a branch is expected, got commit '${target}' " +
                        "(use --detach to detach HEAD at ${commit.name()})"
                )
            }
        }
        emitCheckoutResult(err, result, quiet)
        return 0
    }

    private fun emitCheckoutResult(err: Output, result: CheckoutResult, quiet: Boolean) {
        for (warning in result.warnings) err.line("warning: $warning")
        if (quiet) return
        result.message?.let { err.line(it) }
        for (line in result.carriedOverLocalChanges) err.line(line)
    }

    private fun resolveBranchOrCommit(repository: Repository, target: String): ObjectId {
        repository.refDatabase.resolve("refs/heads/$target")?.let { return it }
        val parser = RevisionParser(repository)
        return try {
            parser.resolveCommit(target)
        } catch (failure: IllegalArgumentException) {
            val resolved = runCatching { parser.resolve(target) }.getOrNull()
                ?: throw CliFailure("invalid reference: $target")
            when (repository.objectDatabase.readRaw(resolved).type) {
                ObjectType.BLOB -> throw CliFailure("unable to read tree (${resolved.name()})")
                ObjectType.TREE ->
                    throw CliFailure("Cannot switch branch to a non-commit '$target'")
                else -> throw CliFailure("invalid reference: $target")
            }
        }
    }

    private fun commandBranch(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var all = false
        var remotesOnly = false
        var verbose = false
        var delete = false
        var forceDelete = false
        var force = false
        var list = false
        val listPatterns = mutableListOf<String>()
        var quiet = false
        var showCurrent = false
        var move = false
        var forceMove = false
        val positional = mutableListOf<String>()
        var after = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (after) {
                positional.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> after = true
                argument == "--all" -> {
                    all = true
                    remotesOnly = false
                }
                argument == "--remotes" -> {
                    remotesOnly = true
                    all = false
                }
                argument == "--verbose" -> verbose = true
                argument == "--delete" -> delete = true
                argument == "--force" -> force = true
                argument == "--quiet" -> quiet = true
                argument == "--show-current" -> showCurrent = true
                argument == "--move" -> move = true
                argument.startsWith("--move=") -> {
                    move = true
                    positional.add(argument.substringAfter('='))
                }
                argument == "--list" -> list = true
                argument.startsWith("--list=") -> {
                    list = true
                    listPatterns.add(argument.substringAfter('='))
                }
                argument == "-l" -> list = true
                argument == "-d" -> delete = true
                argument == "-D" -> {
                    delete = true
                    forceDelete = true
                }
                argument == "-a" -> {
                    all = true
                    remotesOnly = false
                }
                argument == "-r" -> {
                    remotesOnly = true
                    all = false
                }
                argument == "-v" -> verbose = true
                argument == "-f" -> force = true
                argument == "-q" -> quiet = true
                argument == "-m" -> move = true
                argument == "-M" -> {
                    move = true
                    forceMove = true
                }
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("branch")
                argument.startsWith("--") -> unknownOption("branch", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            'a' -> {
                                all = true
                                remotesOnly = false
                            }
                            'r' -> {
                                remotesOnly = true
                                all = false
                            }
                            'v' -> verbose = true
                            'd' -> delete = true
                            'D' -> {
                                delete = true
                                forceDelete = true
                            }
                            'f' -> force = true
                            'q' -> quiet = true
                            'l' -> list = true
                            'm' -> move = true
                            'M' -> {
                                move = true
                                forceMove = true
                            }
                            else -> unknownOption("branch", "-$flag")
                        }
                    }
                }
                else -> positional.add(argument)
            }
            index++
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val service = BranchService(repository)
        if (showCurrent) {
            if (delete || list || move || positional.isNotEmpty()) {
                throw CliFailure("--show-current cannot be combined with other arguments")
            }
            repository.headBranchName()?.let { out.line(it) }
            return 0
        }
        if (move) {
            if (delete || list) {
                return usageFailure("branch", exitCode = 129)
            }
            if (positional.isEmpty() || positional.size > 2) {
                throw CliFailure("branch name required", exitCode = 128)
            }
            val oldName = if (positional.size == 2) positional[0] else null
            val newName = positional.last()
            val result = service.rename(
                oldName,
                newName,
                force = forceMove || force,
                ident = reflogIdentity(host, repository)
            )
            for (warning in result.warnings) err.line("warning: $warning")
            return 0
        }
        if (delete) {
            if (list) return usageFailure("branch", exitCode = 129)
            if (positional.isEmpty()) {
                throw CliFailure("branch name required", exitCode = 128)
            }
            var failed = false
            for (name in positional) {
                try {
                    val result = service.delete(name, forceDelete)
                    for (warning in result.warnings) err.line("warning: $warning")
                    if (!quiet) {
                        out.line(
                            "Deleted branch ${result.name} " +
                                "(was ${abbreviate(repository, result.objectId, 7)})."
                        )
                    }
                } catch (exception: BranchNotMergedException) {
                    err.line("error: ${exception.message}")
                    err.line(
                        "hint: If you are sure you want to delete it, " +
                            "run 'kgit branch -D ${exception.branchName}'"
                    )
                    err.line(
                        "hint: Disable this message with " +
                            "\"kgit config set advice.forceDeleteBranch false\""
                    )
                    failed = true
                } catch (exception: BranchInUseException) {
                    val root = worktreeBranchInUse(
                        host,
                        repository,
                        exception.branchName
                    )?.first ?: host.workTreePath(repository)
                    val suffix = if (root != null) " at '$root'" else ""
                    err.line("error: ${exception.message}$suffix")
                    failed = true
                } catch (exception: BranchNotFoundException) {
                    err.line("error: ${exception.message}")
                    failed = true
                }
            }
            return if (failed) 1 else 0
        }

        val shouldList = list || positional.isEmpty()
        if (shouldList) {
            if (positional.isEmpty() && force && !list) {
                throw CliFailure(
                    "branch name required",
                    exitCode = 129
                )
            }
            val patterns = listPatterns + if (list) positional else emptyList()
            val branches = service.list(includeRemotes = all || remotesOnly, pattern = null)
                .filter { branch -> !remotesOnly || branch.remote }
                .filter { branch ->
                    patterns.isEmpty() || patterns.any { pattern ->
                        when {
                            branch.refName == "HEAD" ->
                                WildMatch.matches(pattern, "HEAD")
                            branch.remote -> {
                                val short = branch.name.removePrefix("remotes/")
                                WildMatch.matches(pattern, short) ||
                                    WildMatch.matches(pattern, branch.name)
                            }
                            else -> WildMatch.matches(pattern, branch.name)
                        }
                    }
                }
            fun branchDisplayName(branch: org.kgit.core.repo.BranchInfo): String =
                if (remotesOnly) branch.name.removePrefix("remotes/") else branch.name
            val width = branches.maxOfOrNull { branchDisplayName(it).length } ?: 0
            for (branch in branches) {
                val mark = if (branch.current) "* " else "  "
                val displayName = branchDisplayName(branch)
                if (branch.symbolicTarget != null) {
                    out.line("$mark$displayName -> ${branch.symbolicTarget}")
                } else if (verbose) {
                    val id = abbreviate(repository, branch.objectId, 7)
                    val subject = commitSubject(repository, branch.objectId)
                    out.line("$mark${displayName.padEnd(width)} $id $subject")
                } else {
                    out.line("$mark$displayName")
                }
            }
            return 0
        }

        if (positional.size > 2) throw CliFailure("too many arguments")
        val name = positional[0]
        val start = positional.getOrNull(1)
        val result = service.create(
            name = name,
            startPoint = start,
            force = force,
            ident = reflogIdentity(host, repository)
        )
        for (warning in result.warnings) err.line("warning: $warning")
        return 0
    }

    private fun commandReset(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var mode = ResetMode.MIXED
        var quiet = false
        val positional = mutableListOf<String>()
        val pathArgs = mutableListOf<String>()
        var after = false
        for (argument in args) {
            if (after) {
                pathArgs.add(argument)
                continue
            }
            when (argument) {
                "--" -> after = true
                "--soft" -> mode = ResetMode.SOFT
                "--mixed" -> mode = ResetMode.MIXED
                "--hard" -> mode = ResetMode.HARD
                "-q", "--quiet" -> quiet = true
                "-h", "--help" -> throw HelpRequested("reset")
                else -> {
                    if (argument.startsWith("-")) unknownOption("reset", argument)
                    positional.add(argument)
                }
            }
        }
        if (positional.size > 1) throw CliFailure("too many arguments")

        if (pathArgs.isNotEmpty()) {
            if (mode != ResetMode.MIXED) {
                val modeName = if (mode == ResetMode.SOFT) "soft" else "hard"
                err.line("fatal: Cannot do $modeName reset with paths.")
                return 128
            }
            val repository = openWorkTreeRepository(host, workDir, gitDirOption)
            val prefix = invocationPrefix(host, workDir, repository)
            val pathspecs = resolvePathspecs(pathArgs, prefix)
            val result = try {
                ResetService(repository).resetPaths(
                    target = positional.firstOrNull() ?: "HEAD",
                    pathspecs = pathspecs
                )
            } catch (exception: IllegalArgumentException) {
                throw CliFailure(exception.message ?: "reset failed")
            }
            if (!quiet) {
                if (result.unstaged.isNotEmpty()) {
                    out.line("Unstaged changes after reset:")
                    for (line in result.unstaged) out.line(line)
                }
            }
            return 0
        }

        val repository = openWorkTreeRepository(host, workDir, gitDirOption)
        val result = try {
            ResetService(repository).reset(
                mode = mode,
                target = positional.firstOrNull() ?: "HEAD",
                ident = reflogIdentity(host, repository)
            )
        } catch (exception: ResetNotUpToDateException) {
            err.line("error: ${exception.message}")
            err.line("fatal: Could not reset index file to revision '${exception.targetArg}'.")
            return 128
        } catch (exception: IllegalArgumentException) {
            throw CliFailure(exception.message ?: "reset failed")
        }
        for (warning in result.warnings) err.line("warning: $warning")
        if (!quiet) {
            result.message?.let { out.line(it) }
            if (mode == ResetMode.MIXED && result.unstaged.isNotEmpty()) {
                out.line("Unstaged changes after reset:")
                for (line in result.unstaged) out.line(line)
            }
        }
        return 0
    }

    private fun commandMerge(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var noFf = false
        var ffOnly = false
        var ff = false
        var sawNoFf = false
        var sawFfOnly = false
        var intoName: String? = null
        var abort = false
        var quit = false
        var continueMerge = false
        var squash = false
        var noCommit = false
        var noEdit = false
        val targetSpecs = mutableListOf<String>()
        val messageParts = mutableListOf<CommitMessage.Input>()
        var afterTerminator = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                targetSpecs.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--ff" -> {
                    ff = true
                    noFf = false
                    ffOnly = false
                }
                argument == "--no-ff" -> {
                    sawNoFf = true
                    noFf = true
                    ff = false
                    ffOnly = false
                }
                argument == "--ff-only" -> {
                    sawFfOnly = true
                    ffOnly = true
                    ff = false
                    noFf = false
                }
                argument == "--into-name" -> {
                    intoName = requiredOptionValue(args, index, argument)
                    index++
                }
                argument.startsWith("--into-name=") ->
                    intoName = argument.substringAfter('=')
                argument == "--abort" -> abort = true
                argument == "--quit" -> quit = true
                argument == "--continue" -> continueMerge = true
                argument == "--squash" -> squash = true
                argument == "--no-commit" -> noCommit = true
                argument == "--no-edit" -> noEdit = true
                argument == "-m" || argument == "--message" -> {
                    messageParts.add(
                        CommitMessage.message(requiredOptionValue(args, index, argument))
                    )
                    index++
                }
                argument.startsWith("-m") && argument.length > 2 ->
                    messageParts.add(CommitMessage.message(argument.substring(2)))
                argument.startsWith("--message=") ->
                    messageParts.add(CommitMessage.message(argument.substringAfter('=')))
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("merge")
                argument.startsWith("-") -> unknownOption("merge", argument)
                else -> targetSpecs.add(argument)
            }
            index++
        }

        if (sawNoFf && sawFfOnly) {
            throw CliFailure("options '--no-ff' and '--ff-only' cannot be used together")
        }
        if (squash && noFf) {
            err.line("fatal: options '--squash' and '--no-ff.' cannot be used together")
            return 128
        }
        if (continueMerge) {
            if (targetSpecs.isNotEmpty() || abort || quit || noFf || ffOnly || ff ||
                intoName != null || noCommit || squash || messageParts.isNotEmpty()
            ) {
                throw CliFailure(
                    "--continue expects no arguments\n\n" + commandUsage("merge"),
                    exitCode = 129
                )
            }
            val repository = openWorkTreeRepository(host, workDir, gitDirOption)
            val mergeState = MergeState(repository.gitDir)
            if (!mergeState.isMergeInProgress()) {
                err.line("fatal: There is no merge in progress (MERGE_HEAD missing).")
                return 128
            }
            val unmerged = repository.indexFile.read().entries
                .filter { it.stage != 0 }
                .map { it.path }
                .distinct()
            if (unmerged.isNotEmpty()) {
                for (path in unmerged) out.line("U\t$path")
                err.line("error: Committing is not possible because you have unmerged files.")
                err.line("hint: Fix them up in the work tree, and then use 'kgit add/rm <file>'")
                err.line("hint: as appropriate to mark resolution and make a commit.")
                err.line("fatal: Exiting because of an unresolved conflict.")
                return 128
            }
            val rawMessage = mergeState.strippedMergeMessage()
                ?: throw CliFailure("MERGE_MSG is missing")
            val message = CommitMessage.cleanupWhitespace(rawMessage)
            if (message.isEmpty()) {
                err.line("Aborting commit due to empty commit message.")
                return 1
            }
            val subject = CommitMessage.subject(message)
            val identities = IdentityResolver(
                repository.config,
                host.env,
                host.currentEpochSeconds(),
                host.currentOffsetMinutes()
            ).resolveIdentities()
            val result = CommitService(repository).commit(
                author = identities.author,
                committer = identities.committer,
                messageBytes = message
            )
            for (warning in result.warnings) err.line("warning: $warning")
            val branch = repository.headBranchName() ?: "detached HEAD"
            out.line(
                "[$branch ${abbreviate(repository, result.id, 7)}] $subject"
            )
            return 0
        }
        if (quit) {
            if (targetSpecs.isNotEmpty() || abort || noFf || ffOnly || ff || intoName != null ||
                noCommit || squash || messageParts.isNotEmpty()
            ) {
                throw CliFailure("--quit cannot be combined with other merge arguments")
            }
            val repository = openWorkTreeRepository(host, workDir, gitDirOption)
            MergeState(repository.gitDir).clearMergeFiles(keepSquashMessage = true)
            return 0
        }
        if (abort) {
            if (targetSpecs.isNotEmpty() || noFf || ffOnly || ff || intoName != null ||
                noCommit || squash || messageParts.isNotEmpty()
            ) {
                throw CliFailure("--abort cannot be combined with other merge arguments")
            }
            val repository = openWorkTreeRepository(host, workDir, gitDirOption)
            if (!MergeState(repository.gitDir).isMergeInProgress()) {
                err.line("fatal: There is no merge to abort (MERGE_HEAD missing).")
                return 128
            }
            val result = MergeService(repository).abort(reflogIdentity(host, repository))
            for (warning in result.warnings) err.line("warning: $warning")
            return 0
        }

        if (targetSpecs.isEmpty()) usageFailure("merge", exitCode = 129)
        val repository = openWorkTreeRepository(host, workDir, gitDirOption)
        val parser = RevisionParser(repository)
        val resolved = ArrayList<Pair<String, ObjectId>>()
        for (spec in targetSpecs) {
            if (parser.isRange(spec)) {
                err.line("merge: $spec - not something we can merge")
                return 1
            }
            val target = try {
                parser.resolveCommit(spec)
            } catch (_: IllegalArgumentException) {
                err.line("merge: $spec - not something we can merge")
                return 1
            } catch (_: AmbiguousObjectException) {
                err.line("merge: $spec - not something we can merge")
                return 1
            } catch (_: NoSuchObjectException) {
                err.line("merge: $spec - not something we can merge")
                return 1
            }
            resolved.add(spec to target)
        }

        // Git's reduce_heads removes duplicate ids and any head that is an
        // ancestor of another named head. Heads already contained in HEAD are
        // then dropped as no-ops. What survives decides between the ordinary
        // single-target merge and the octopus strategy.
        val deduplicated = LinkedHashMap<ObjectId, String>()
        for ((spec, id) in resolved) {
            if (!deduplicated.containsKey(id)) deduplicated[id] = spec
        }
        val ids = deduplicated.keys.toList()
        val reduced = ids.filter { candidate ->
            ids.none { other ->
                other != candidate && MergeBase.isAncestor(repository, candidate, other)
            }
        }
        val headId = repository.headCommitId()
        val effective = reduced.filter { id ->
            headId == null || !MergeBase.isAncestor(repository, id, headId)
        }
        val chosen = if (effective.isEmpty()) {
            val first = deduplicated.entries.first()
            listOf(first.key to first.value)
        } else {
            effective.map { it to deduplicated.getValue(it) }
        }
        val identities = IdentityResolver(
            repository.config,
            host.env,
            host.currentEpochSeconds(),
            host.currentOffsetMinutes()
        ).resolveIdentities()
        val quotePaths = repository.config.getBoolean("core", null, "quotepath") ?: true

        val result = try {
            if (chosen.size == 1) {
                val (target, spec) = chosen.first()
                val defaultMessage = "${mergeDescription(repository, spec)}\n"
                val message = if (messageParts.isEmpty()) {
                    defaultMessage
                } else {
                    CommitMessage.cleanupWhitespace(CommitMessage.compose(messageParts))
                        .decodeToString()
                }
                MergeService(repository).merge(
                    target = target,
                    author = identities.author,
                    committer = identities.committer,
                    message = message,
                    noFf = noFf,
                    ffOnly = ffOnly,
                    targetArg = spec,
                    targetLabel = spec,
                    commit = !noCommit,
                    ff = ff,
                    intoName = intoName,
                    squash = squash
                )
            } else {
                val message = if (messageParts.isEmpty()) {
                    null
                } else {
                    CommitMessage.cleanupWhitespace(CommitMessage.compose(messageParts))
                        .decodeToString()
                }
                MergeService(repository).octopusMerge(
                    targets = chosen.map { it.first },
                    targetArgs = chosen.map { it.second },
                    author = identities.author,
                    committer = identities.committer,
                    message = message,
                    noFf = noFf,
                    ffOnly = ffOnly,
                    commit = !noCommit,
                    ff = ff,
                    intoName = intoName,
                    squash = squash
                )
            }
        } catch (exception: OctopusMergeConflictException) {
            exception.fastForwardedTo?.let { out.line("Fast-forwarding to: $it") }
            for (target in exception.attemptedTargets) {
                out.line("Trying simple merge with $target")
            }
            out.line("Simple merge did not work, trying automatic merge.")
            for (path in exception.paths) {
                out.line("Auto-merging ${displayMergePath(path, quotePaths)}")
            }
            if (squash) out.line("Squash commit -- not updating HEAD")
            for (path in exception.paths) {
                err.line("ERROR: content conflict in ${displayMergePath(path, true)}")
            }
            err.line("fatal: merge program failed")
            out.line("Automated merge did not work.")
            out.line("Should not be doing an octopus.")
            err.line("Merge with strategy octopus failed.")
            return 2
        } catch (exception: MergeLocalChangesException) {
            err.text((exception.message ?: "merge refused") + "\n")
            return exception.exitCode
        } catch (exception: MergeRefusedException) {
            err.text((exception.message ?: "merge refused") + "\n")
            return 128
        }

        for (warning in result.warnings) out.line("warning: $warning")
        if (result.octopus) {
            result.fastForwardedTo?.let { out.line("Fast-forwarding to: $it") }
            for (target in result.simpleMergeTargets) {
                out.line("Trying simple merge with $target")
            }
            if (result.status == MergeStatus.CONFLICT) {
                out.line("Simple merge did not work, trying automatic merge.")
                val paths = result.conflicts.map { it.path }.distinct().sorted()
                for (path in paths) {
                    out.line("Auto-merging ${displayMergePath(path, quotePaths)}")
                }
                if (result.squash) out.line("Squash commit -- not updating HEAD")
                for (path in paths) {
                    err.line("ERROR: content conflict in ${displayMergePath(path, true)}")
                }
                err.line("fatal: merge program failed")
                out.line("Automatic merge failed; fix conflicts and then commit the result.")
                return 1
            }
            for (path in result.autoMerging) {
                out.line("Auto-merging ${displayMergePath(path, quotePaths)}")
            }
            if (result.squash) {
                out.line("Squash commit -- not updating HEAD")
            } else if (result.committed) {
                out.line("Merge made by the 'octopus' strategy.")
            }
            if (!result.committed) {
                err.line(
                    "Automatic merge went well; stopped before committing as requested"
                )
            }
            return 0
        }
        when (result.status) {
            MergeStatus.UP_TO_DATE -> out.line("Already up to date.")
            MergeStatus.FAST_FORWARD -> {
                out.line("Fast-forward")
                if (result.squash) out.line("Squash commit -- not updating HEAD")
            }
            MergeStatus.MERGED -> {
                for (path in result.autoMerging) {
                    out.line("Auto-merging ${displayMergePath(path, quotePaths)}")
                }
                if (result.squash) {
                    out.line("Squash commit -- not updating HEAD")
                    err.line(
                        "Automatic merge went well; stopped before committing as requested"
                    )
                } else if (result.committed) {
                    out.line("Merge made by the 'ort' strategy.")
                } else {
                    err.line(
                        "Automatic merge went well; stopped before committing as requested"
                    )
                }
            }
            MergeStatus.CONFLICT -> {
                val conflictByPath = result.conflicts.associateBy { it.path }
                val autoMerging = result.autoMerging.toHashSet()
                val paths = (result.autoMerging + result.conflicts.map { it.path })
                    .distinct()
                    .sorted()
                for (path in paths) {
                    val conflict = conflictByPath[path]
                    if (path in autoMerging) {
                        out.line("Auto-merging ${displayMergePath(path, quotePaths)}")
                    }
                    if (conflict != null) {
                        out.line(
                            mergeConflictLine(
                                conflict,
                                chosen.first().second,
                                quotePaths
                            )
                        )
                    }
                }
                if (result.squash) out.line("Squash commit -- not updating HEAD")
                out.line(
                    "Automatic merge failed; fix conflicts and then commit the result."
                )
                return 1
            }
        }
        return 0
    }

    private fun mergeDescription(repository: Repository, spec: String): String {
        val parser = RevisionParser(repository)
        val refName = parser.resolveRefName(spec)
        if (refName != null) {
            if (refName.startsWith("refs/heads/")) {
                val name = if (spec.startsWith("refs/heads/")) {
                    spec
                } else {
                    refName.removePrefix("refs/heads/")
                }
                return "Merge branch '$name'"
            }
            if (refName.startsWith("refs/tags/")) {
                val name = if (spec.startsWith("refs/tags/")) {
                    spec
                } else {
                    refName.removePrefix("refs/tags/")
                }
                return "Merge tag '$name'"
            }
        }
        return "Merge commit '$spec'"
    }

    private fun mergeConflictLine(
        conflict: MergeConflict,
        targetSpec: String,
        quotePaths: Boolean
    ): String {
        val path = displayMergePath(conflict.path, quotePaths)
        return when (conflict.type) {
            MergeConflictType.ADD_ADD ->
                "CONFLICT (add/add): Merge conflict in $path"
            MergeConflictType.MODIFY_DELETE ->
                "CONFLICT (modify/delete): $path deleted in $targetSpec and modified " +
                    "in HEAD.  Version HEAD of $path left in tree."
            MergeConflictType.DELETE_MODIFY ->
                "CONFLICT (modify/delete): $path deleted in HEAD and modified in " +
                    "$targetSpec.  Version $targetSpec of $path left in tree."
            else -> "CONFLICT (content): Merge conflict in $path"
        }
    }

    private fun displayMergePath(path: String, quotePaths: Boolean): String =
        GitPathQuote.quote(path.encodeToByteArray(), quotePaths).decodeToString()

    private fun commandTag(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var list = false
        val listPatterns = mutableListOf<String>()
        var delete = false
        var annotate = false
        var force = false
        val messageParts = mutableListOf<CommitMessage.Input>()
        val positional = mutableListOf<String>()
        var after = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (after) {
                positional.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> after = true
                argument == "-l" || argument == "--list" -> list = true
                argument.startsWith("--list=") -> {
                    list = true
                    listPatterns.add(argument.substringAfter('='))
                }
                argument == "-d" || argument == "--delete" -> delete = true
                argument == "-a" || argument == "--annotate" -> annotate = true
                argument == "-f" || argument == "--force" -> force = true
                argument == "-m" || argument == "--message" -> {
                    messageParts.add(
                        CommitMessage.message(requiredOptionValue(args, index, argument))
                    )
                    index++
                }
                argument.startsWith("--message=") ->
                    messageParts.add(CommitMessage.message(argument.substringAfter('=')))
                argument == "-F" || argument == "--file" -> {
                    val name = requiredOptionValue(args, index, argument)
                    messageParts.add(
                        CommitMessage.fileContent(readMessageFile(host, name, workDir))
                    )
                    index++
                }
                argument.startsWith("--file=") -> {
                    val name = argument.substringAfter('=')
                    messageParts.add(
                        CommitMessage.fileContent(readMessageFile(host, name, workDir))
                    )
                }
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("tag")
                argument.startsWith("--") -> unknownOption("tag", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    var position = 1
                    while (position < argument.length) {
                        when (val flag = argument[position]) {
                            'l' -> list = true
                            'd' -> delete = true
                            'a' -> annotate = true
                            'f' -> force = true
                            'm', 'F' -> {
                                val remainder = argument.substring(position + 1)
                                val value = if (remainder.isNotEmpty()) {
                                    remainder
                                } else {
                                    args.getOrNull(index + 1)
                                        ?: throw CliFailure(
                                            "option -$flag requires a value",
                                            exitCode = 129,
                                            prefix = "error"
                                        )
                                }
                                if (remainder.isEmpty()) index++
                                messageParts.add(
                                    if (flag == 'm') {
                                        CommitMessage.message(value)
                                    } else {
                                        CommitMessage.fileContent(
                                            readMessageFile(host, value, workDir)
                                        )
                                    }
                                )
                                position = argument.length
                                continue
                            }
                            else -> unknownOption("tag", "-$flag")
                        }
                        position++
                    }
                }
                else -> positional.add(argument)
            }
            index++
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val service = TagService(repository)
        if (delete) {
            if (list) {
                throw CliFailure(
                    "options '-d' and '-l' cannot be used together",
                    exitCode = 129,
                    prefix = "error"
                )
            }
            // Git treats `git tag -d` with no names as a successful no-op, but
            // rejects tags options that only apply to creation or listing.
            if (positional.isEmpty()) {
                if (annotate || force || messageParts.isNotEmpty()) {
                    return usageFailure("tag", exitCode = 129)
                }
                return 0
            }
            var failed = false
            for (name in positional) {
                try {
                    val id = service.delete(name)
                    out.line(
                        "Deleted tag '$name' (was ${abbreviate(repository, id, 7)})"
                    )
                } catch (exception: TagNotFoundException) {
                    err.line("error: ${exception.message}")
                    failed = true
                }
            }
            return if (failed) 1 else 0
        }

        if (list || positional.isEmpty()) {
            if (positional.isEmpty() && (annotate || force || messageParts.isNotEmpty()) && !list) {
                throw CliFailure(
                    "tag name required",
                    exitCode = 129
                )
            }
            val patterns = listPatterns + positional
            for (tag in service.list(pattern = null)) {
                if (patterns.isEmpty() ||
                    patterns.any { WildMatch.matches(it, tag.name) }
                ) {
                    out.line(tag.name)
                }
            }
            return 0
        }
        if (positional.size > 2) throw CliFailure("too many arguments")
        val name = positional[0]
        val revision = positional.getOrNull(1) ?: "HEAD"
        val annotated = annotate || messageParts.isNotEmpty()
        if (annotated && messageParts.isEmpty()) {
            throw CliFailure(
                "no tag message was given (use -m or -F; interactive editors are not supported)"
            )
        }
        val target = try {
            RevisionParser(repository).resolve(revision)
        } catch (exception: IllegalArgumentException) {
            throw CliFailure(
                "Failed to resolve '$revision' as a valid ref. (${exception.message})"
            )
        }

        val result = if (annotated) {
            val tagger = IdentityResolver(
                repository.config,
                host.env,
                host.currentEpochSeconds(),
                host.currentOffsetMinutes()
            ).resolveCommitter()
            try {
                service.createAnnotated(
                    name = name,
                    target = target,
                    messageBytes = CommitMessage.compose(messageParts),
                    tagger = tagger,
                    force = force
                )
            } catch (exception: TagAlreadyExistsException) {
                throw CliFailure(exception.message ?: "tag already exists")
            }
        } else {
            try {
                service.createLightweight(
                    name,
                    target,
                    force,
                    ident = reflogIdentity(host, repository)
                )
            } catch (exception: TagAlreadyExistsException) {
                throw CliFailure(exception.message ?: "tag already exists")
            }
        }
        for (warning in result.warnings) err.line("warning: $warning")
        if (result.forced) {
            val previous = result.previousId
            if (previous != null) {
                out.line(
                    "Updated tag '${result.name}' (was ${abbreviate(repository, previous, 7)})"
                )
            }
        }
        return 0
    }

    private fun commandReflog(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var expire = false
        var delete = false
        var dryRun = false
        var updateRef = false
        var verbose = false
        var all = false
        var oneline = false
        var maxCount: Int? = null
        var format: String? = null
        var expireValue: String? = null
        var expireUnreachable: String? = null
        val positional = mutableListOf<String>()
        val rawPathspecs = mutableListOf<String>()
        var afterTerminator = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                if (expire || delete) {
                    positional.add(argument)
                } else {
                    rawPathspecs.add(argument)
                }
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "expire" && positional.isEmpty() && !expire && !delete ->
                    expire = true
                argument == "delete" && positional.isEmpty() && !expire && !delete ->
                    delete = true
                argument == "show" && positional.isEmpty() && !expire && !delete -> Unit
                (delete || expire) && (argument == "-n" || argument == "--dry-run") ->
                    dryRun = true
                (delete || expire) && argument == "--updateref" -> updateRef = true
                (delete || expire) && argument == "--verbose" -> verbose = true
                delete && argument == "--rewrite" -> throw CliFailure(
                    "--rewrite is not supported"
                )
                argument == "--all" -> all = true
                argument == "--oneline" -> oneline = true
                argument == "-n" || argument == "--max-count" -> {
                    maxCount = requiredOptionValue(args, index, argument).toIntOrNull()
                        ?: throw CliFailure("invalid max count")
                    index++
                }
                argument.startsWith("-n") && argument.length > 2 ->
                    maxCount = argument.substring(2).toIntOrNull()
                        ?: throw CliFailure("invalid max count")
                argument.startsWith("--max-count=") ->
                    maxCount = argument.substringAfter('=').toIntOrNull()
                        ?: throw CliFailure("invalid max count")
                argument.startsWith("--format=") -> format = argument.substringAfter('=')
                argument == "--expire" -> {
                    expireValue = requiredOptionValue(args, index, argument)
                    index++
                }
                argument == "--expire-unreachable" -> {
                    expireUnreachable = requiredOptionValue(args, index, argument)
                    index++
                }
                argument.startsWith("--expire=") -> expireValue = argument.substringAfter('=')
                argument.startsWith("--expire-unreachable=") ->
                    expireUnreachable = argument.substringAfter('=')
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("reflog")
                argument.startsWith("-") -> unknownOption("reflog", argument)
                else -> positional.add(argument)
            }
            index++
        }
        val repository = openRepository(host, workDir, gitDirOption)
        val writer = ReflogWriter(repository.gitDir, repository.config)
        if (delete) {
            if (all) throw CliFailure("--all cannot be combined with delete")
            if (positional.isEmpty()) {
                err.line("error: no reflog specified to delete")
                return 255
            }
            for (spec in positional) {
                val at = spec.lastIndexOf("@{")
                if (at <= 0 || !spec.endsWith("}")) {
                    err.line("error: not a reflog: $spec")
                    return 255
                }
                val rawSelector = spec.substring(at + 2, spec.length - 1).trim()
                val selector = if (rawSelector.isEmpty()) {
                    0
                } else {
                    rawSelector.toIntOrNull() ?: continue
                }
                if (selector < 0) continue
                val refPart = spec.substring(0, at)
                val ref = when {
                    refPart == "HEAD" -> "HEAD"
                    refPart.startsWith("refs/") -> refPart
                    else -> listOf(
                        "refs/heads/$refPart",
                        "refs/tags/$refPart",
                        "refs/remotes/$refPart"
                    ).firstOrNull { writer.read(it) != null }
                }
                val text = ref?.let { writer.read(it) }
                if (ref == null || text == null) {
                    err.line("error: no reflog for '$spec'")
                    return 255
                }
                val entries = text.lineSequence().filter { it.isNotBlank() }.toList()
                val lineIndex = entries.size - 1 - selector
                if (lineIndex !in entries.indices) continue
                if (dryRun) continue
                val remaining = entries.toMutableList()
                remaining.removeAt(lineIndex)
                writer.replace(ref, remaining)
                if (updateRef && selector == 0 && ref != "HEAD" &&
                    remaining.isNotEmpty()
                ) {
                    val top = parseReflogLine(remaining.last())
                    val current = repository.refDatabase.get(ref)
                    if (top != null && current is DirectRef) {
                        if (top.newId == ObjectId.ZERO) {
                            repository.refDatabase.delete(ref)
                        } else {
                            repository.refDatabase.update(ref, top.newId)
                        }
                    }
                }
            }
            return 0
        }
        if (expire) {
            if (expireValue != null && !ReflogExpiry.isValidExpiryTime(expireValue)) {
                throw CliFailure("invalid timestamp '$expireValue' given to '--expire'")
            }
            if (expireUnreachable != null &&
                !ReflogExpiry.isValidExpiryTime(expireUnreachable)
            ) {
                throw CliFailure(
                    "invalid timestamp '$expireUnreachable' given to '--expire-unreachable'"
                )
            }
            val now = host.currentEpochSeconds()
            fun runExpire(targets: List<String>?) {
                val result = ReflogExpiry(repository).expire(
                    now,
                    reachableExpire = expireValue,
                    unreachableExpire = expireUnreachable ?: expireValue,
                    refs = targets,
                    dryRun = dryRun,
                    updateRef = updateRef,
                    verbose = verbose
                )
                for (warning in result.warnings) err.line("warning: $warning")
                if (verbose) {
                    val prefix = if (dryRun) "would prune " else "prune "
                    for (message in result.prunedMessages) out.line(prefix + message)
                }
            }
            if (all) runExpire(null)
            for (spec in positional) {
                val ref = resolveReflogExpireTarget(repository, spec)
                if (ref == null) {
                    if (spec == "HEAD") continue
                    throw CliFailure(
                        "reflog could not be found: '$spec'",
                        exitCode = 255,
                        prefix = "error"
                    )
                }
                runExpire(listOf(ref))
            }
            return 0
        }
        if (all && positional.isNotEmpty()) {
            throw CliFailure("--all cannot be combined with a ref")
        }
        val refs = if (all) {
            listOf("HEAD") + repository.refDatabase.list("")
                .map { it.name }
                .filter { writer.read(it) != null }
        } else {
            listOf(resolveReflogName(repository, positional.firstOrNull() ?: "HEAD"))
        }
        val limit = maxCount ?: Int.MAX_VALUE
        val reflogPathspecs = compilePathspecs(rawPathspecs)
        val diffService = if (reflogPathspecs.isEmpty()) null else DiffService(repository)
        for (ref in refs) {
            val text = writer.read(ref) ?: continue
            val entries = text.lineSequence().filter { it.isNotBlank() }.toList()
            val display = reflogDisplayName(ref)
            var displayed = 0
            val reversed = entries.asReversed().toList()
            for ((reverseIndex, line) in reversed.withIndex()) {
                if (displayed >= limit) break
                val entry = parseReflogLine(line) ?: continue
                // Git's reflog walk does not print entries that delete the ref
                // (new id is all zero), but keeps their original selector index.
                if (entry.newId == ObjectId.ZERO) continue
                if (diffService != null) {
                    val touched = try {
                        diffService.commitToParent(entry.newId, reflogPathspecs).isNotEmpty()
                    } catch (_: Exception) {
                        false
                    }
                    if (!touched) continue
                }
                val originalIndex = reverseIndex
                val selector = "$display@{$originalIndex}"
                val rendered = if (format != null) {
                    renderReflogFormat(repository, format!!, entry, selector)
                } else {
                    buildString {
                        append(abbreviate(repository, entry.newId, 7))
                        append(' ')
                        append(selector)
                        append(": ")
                        append(entry.message)
                    }
                }
                out.line(rendered)
                displayed++
            }
        }
        return 0
    }

    private data class ReflogLine(
        val oldId: ObjectId,
        val newId: ObjectId,
        val name: String,
        val email: String,
        val timestamp: Long,
        val message: String
    )

    private fun parseReflogLine(line: String): ReflogLine? {
        val header = line.substringBefore('\t')
        val parts = header.split(' ')
        if (parts.size < 5) return null
        val oldId = ObjectId.fromHexOrNull(parts[0]) ?: return null
        val newId = ObjectId.fromHexOrNull(parts[1]) ?: return null
        val timestamp = parts[parts.size - 2].toLongOrNull() ?: return null
        val ident = parts.subList(2, parts.size - 2).joinToString(" ")
        val open = ident.indexOf('<')
        val close = ident.lastIndexOf('>')
        val name = if (open >= 0) ident.substring(0, open).trim() else ident.trim()
        val email = if (open >= 0 && close > open) ident.substring(open + 1, close) else ""
        return ReflogLine(oldId, newId, name, email, timestamp, line.substringAfter('\t', ""))
    }

    private fun renderReflogFormat(
        repository: Repository,
        format: String,
        entry: ReflogLine,
        selector: String
    ): String = buildString {
        var index = 0
        while (index < format.length) {
            val character = format[index]
            if (character != '%' || index + 1 >= format.length) {
                append(character)
                index++
                continue
            }
            when (format[index + 1]) {
                'h' -> append(abbreviate(repository, entry.newId, 7))
                'H' -> append(entry.newId.name())
                'g' -> {
                    when (format.getOrNull(index + 2)) {
                        'D' -> { append(selector); index++ }
                        'd' -> { append(selector); index++ }
                        's' -> { append(entry.message); index++ }
                        'n' -> { append(entry.name); index++ }
                        'e' -> { append(entry.email); index++ }
                        else -> append('%')
                    }
                }
                's' -> append(entry.message)
                'a' -> append(entry.name)
                'e' -> append(entry.email)
                'c' -> {
                    if (format.getOrNull(index + 2) == 't') {
                        append(entry.timestamp)
                        index++
                    } else {
                        append('%')
                    }
                }
                '%' -> append('%')
                else -> {
                    append('%')
                    append(format[index + 1])
                }
            }
            index += 2
        }
    }

    private fun resolveReflogName(repository: Repository, value: String): String {
        if (value == "HEAD") return "HEAD"
        val candidates = if (value.startsWith("refs/")) {
            listOf(value)
        } else {
            listOf("refs/heads/$value", "refs/tags/$value", "refs/remotes/$value")
        }
        return candidates.firstOrNull { repository.refDatabase.resolve(it) != null }
            ?: throw CliFailure("unknown ref: $value")
    }

    /**
     * Resolves a `reflog expire` ref argument the way Git does: among the
     * dwim candidates (`refs/<name>`, `refs/tags/...`, `refs/heads/...`,
     * `refs/remotes/...`), the first one that both exists as a ref and has a
     * reflog file wins. `HEAD` is special: a missing HEAD reflog is silently
     * ignored by Git, while other missing reflogs are errors.
     */
    private fun resolveReflogExpireTarget(repository: Repository, value: String): String? {
        if (value == "HEAD") {
            return if (repository.gitDir.isFile("logs/HEAD")) "HEAD" else null
        }
        val candidates = if (value.startsWith("refs/")) {
            listOf(value)
        } else {
            listOf(
                "refs/$value",
                "refs/tags/$value",
                "refs/heads/$value",
                "refs/remotes/$value"
            )
        }
        return candidates.firstOrNull { candidate ->
            repository.refDatabase.get(candidate) != null &&
                repository.gitDir.isFile("logs/$candidate")
        }
    }

    private fun reflogDisplayName(ref: String): String = when {
        ref == "HEAD" -> "HEAD"
        ref.startsWith("refs/heads/") -> ref.removePrefix("refs/heads/")
        ref.startsWith("refs/tags/") -> ref.removePrefix("refs/tags/")
        ref.startsWith("refs/remotes/") -> ref.removePrefix("refs/remotes/")
        else -> ref
    }

    private fun commandFetch(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var quiet = false
        var prune = false
        var dryRun = false
        var tags = false
        var noTags = false
        var all = false
        var force = false
        val positional = mutableListOf<String>()
        var afterTerminator = false
        for (argument in args) {
            if (afterTerminator) {
                positional.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "-p" || argument == "--prune" -> prune = true
                argument == "--dry-run" -> dryRun = true
                argument == "-t" || argument == "--tags" -> {
                    tags = true
                    noTags = false
                }
                argument == "--no-tags" -> {
                    noTags = true
                    tags = false
                }
                argument == "--all" -> all = true
                argument == "-f" || argument == "--force" -> force = true
                argument == "--no-progress" || argument == "--progress" -> Unit
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("fetch")
                argument.startsWith("-") && !argument.startsWith("--") &&
                    argument.length > 2 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            'q' -> quiet = true
                            'p' -> prune = true
                            't' -> {
                                tags = true
                                noTags = false
                            }
                            'f' -> force = true
                            'h' -> throw HelpRequested("fetch")
                            else -> unknownOption("fetch", "-$flag")
                        }
                    }
                }
                argument.startsWith("-") -> unknownOption("fetch", argument)
                else -> positional.add(argument)
            }
        }
        val repository = openRepository(host, workDir, gitDirOption)
        val currentBranch = repository.headBranchName()
        val currentMerge = currentBranch?.let {
            repository.config.getString("branch", it, "merge")
        }
        val explicitRemote = positional.firstOrNull()
        val remoteNames: List<String?> = when {
            all -> repository.config.subsections("remote").sorted()
            explicitRemote != null &&
                repository.config.getString("remote", explicitRemote, "url") != null ->
                listOf(explicitRemote)
            explicitRemote != null -> listOf(null)
            else -> listOf(
                currentBranch?.let {
                    repository.config.getString("branch", it, "remote")
                } ?: "origin"
            )
        }
        val refspecs = if (explicitRemote != null && !all) positional.drop(1) else emptyList()
        var exitCode = 0
        val results = ArrayList<Pair<String?, FetchResult>>()
        for ((remoteIndex, remoteName) in remoteNames.withIndex()) {
            val url = when {
                remoteName != null ->
                    repository.config.getAll("remote", remoteName, "url").firstOrNull()
                else -> explicitRemote
            } ?: run {
                err.line("fatal: No remote repository specified.")
                return 128
            }
            val fileSourcePath = localPathFromFileUrl(host, url, workDir)
            if (fileSourcePath == null && (url.contains("://") || url.startsWith("git@"))) {
                err.line("fatal: network transport is not supported: $url")
                return 128
            }
            val sourcePath = fileSourcePath
                ?: if (url.startsWith("/")) url else host.resolvePath(workDir, url)
            val source = try {
                host.openRepositoryAt(sourcePath)
            } catch (_: Exception) {
                err.line("fatal: '$url' does not appear to be a git repository")
                err.line("fatal: Could not read from remote repository.")
                err.line("")
                err.line("Please make sure you have the correct access rights")
                err.line("and the repository exists.")
                return 128
            }
            val result = FetchService(
                local = repository,
                source = source,
                remoteUrl = url,
                ident = reflogIdentity(host, repository)
            ).fetch(
                FetchOptions(
                    remoteName = remoteName,
                    refspecs = refspecs,
                    prune = prune,
                    tags = tags,
                    noTags = noTags,
                    force = force,
                    dryRun = dryRun,
                    quiet = quiet,
                    currentMerge = currentMerge,
                    commandArgs = if (all && remoteNames.size > 1) {
                        listOf(
                            "--append",
                            "--no-auto-gc",
                            "--no-write-commit-graph"
                        ) + args.filterNot { it == "--all" } +
                            (remoteName ?: explicitRemote.orEmpty())
                    } else {
                        args
                    },
                    appendFetchHead = all && remoteIndex > 0,
                    notForMerge = all && remoteIndex > 0
                )
            )
            results.add(remoteName to result)
            if (result.exitCode != 0) exitCode = result.exitCode
        }
        if (all && remoteNames.size > 1 && !quiet) {
            for (remoteName in remoteNames) {
                out.line("Fetching ${remoteName ?: explicitRemote}")
            }
        }
        for ((_, result) in results) {
            for (line in result.stdout) out.line(line)
            for (line in result.stderr) err.line(line)
        }
        return exitCode
    }

    private data class LinkedWorktreeInfo(
        val metadataPath: String,
        val path: String?,
        val headId: ObjectId?,
        val branch: String?,
        val detached: Boolean,
        val locked: String?,
        val prunableReason: String? = null
    )

    private fun commonDirPath(host: CliHost, repository: Repository): String =
        (repository.commonDir as? RootedFileStore)?.rootPath
            ?: host.gitDirPath(repository)

    private fun worktreesRoot(host: CliHost, repository: Repository): String =
        commonDirPath(host, repository) + "/worktrees"

    private fun mainWorktreePath(host: CliHost, repository: Repository): String {
        val common = commonDirPath(host, repository)
        val parent = host.parentPath(common)
        return if (host.fileName(common) == ".git" && parent != null) parent else common
    }

    private fun readWorktreeHead(
        host: CliHost,
        repository: Repository,
        path: String
    ): Triple<ObjectId?, String?, Boolean> {
        val text = try {
            host.readText(path).trim()
        } catch (_: Exception) {
            return Triple(null, null, false)
        }
        if (text.startsWith("ref: ")) {
            val ref = text.removePrefix("ref: ").trim()
            val branch = if (ref.startsWith("refs/heads/")) {
                ref.removePrefix("refs/heads/")
            } else {
                null
            }
            return Triple(repository.refDatabase.resolve(ref), branch, false)
        }
        val id = ObjectId.fromHexOrNull(text)
        return Triple(id, null, id != null)
    }

    private fun linkedWorktrees(
        host: CliHost,
        repository: Repository
    ): List<LinkedWorktreeInfo> {
        val root = worktreesRoot(host, repository)
        if (!host.isDirectory(root)) return emptyList()
        val result = ArrayList<LinkedWorktreeInfo>()
        for (name in host.listDirectory(root).sorted()) {
            val metadata = "$root/$name"
            if (!host.isDirectory(metadata)) continue
            val dotGitPath = try {
                host.readText("$metadata/gitdir").trim()
            } catch (_: Exception) {
                null
            }
            val worktreePath = dotGitPath?.let { host.parentPath(it) }
            val (headId, branch, detached) = readWorktreeHead(
                host,
                repository,
                "$metadata/HEAD"
            )
            val lockedPath = "$metadata/locked"
            val locked = if (host.pathExists(lockedPath)) {
                try {
                    host.readText(lockedPath).trim()
                } catch (_: Exception) {
                    ""
                }
            } else {
                null
            }
            val prunableReason = when {
                locked != null -> null
                dotGitPath == null -> "gitdir file does not exist"
                !host.pathExists(dotGitPath) ->
                    "gitdir file points to non-existent location"
                else -> null
            }
            result.add(
                LinkedWorktreeInfo(
                    metadataPath = metadata,
                    path = worktreePath,
                    headId = headId,
                    branch = branch,
                    detached = detached,
                    locked = locked,
                    prunableReason = prunableReason
                )
            )
        }
        return result
    }

    private fun worktreeBranchInUse(
        host: CliHost,
        repository: Repository,
        branch: String
    ): Pair<String, String>? {
        val mainPath = mainWorktreePath(host, repository)
        val mainHead = readWorktreeHead(
            host,
            repository,
            commonDirPath(host, repository) + "/HEAD"
        )
        if (mainHead.second == branch) return mainPath to mainPath
        for (record in linkedWorktrees(host, repository)) {
            if (record.branch == branch && record.path != null) {
                return record.path to record.path
            }
        }
        return null
    }

    private fun commandWorktree(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        val subcommand = args.firstOrNull()
        val rest = if (args.isEmpty()) emptyList() else args.drop(1)
        if (subcommand == null || subcommand == "-h" || subcommand == "--help") {
            throw HelpRequested("worktree")
        }
        return when (subcommand) {
            "add" -> worktreeAdd(rest, workDir, gitDirOption, out, err, host)
            "list" -> worktreeList(rest, workDir, gitDirOption, out, err, host)
            "remove" -> worktreeRemove(rest, workDir, gitDirOption, err, host)
            "move" -> worktreeMove(rest, workDir, gitDirOption, err, host)
            "repair" -> worktreeRepair(rest, workDir, gitDirOption, err, host)
            "prune" -> worktreePrune(rest, workDir, gitDirOption, err, host)
            "lock" -> worktreeLock(rest, workDir, gitDirOption, err, host, lock = true)
            "unlock" -> worktreeLock(rest, workDir, gitDirOption, err, host, lock = false)
            else -> {
                err.text(commandUsage("worktree") + "\n")
                129
            }
        }
    }

    private fun worktreeAdd(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var createBranch: String? = null
        var resetBranch: String? = null
        var detach = false
        var force = false
        var quiet = false
        var noCheckout = false
        val positional = mutableListOf<String>()
        var afterTerminator = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                positional.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--detach" -> detach = true
                argument == "-f" || argument == "--force" -> force = true
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "--no-checkout" -> noCheckout = true
                argument == "--checkout" -> noCheckout = false
                argument == "-b" || argument == "-B" -> {
                    val value = args.getOrNull(index + 1)
                        ?: throw CliFailure("option '$argument' requires a value")
                    index++
                    if (argument == "-b") createBranch = value else resetBranch = value
                }
                argument.startsWith("-b") && argument.length > 2 -> {
                    createBranch = argument.substring(2)
                }
                argument.startsWith("-B") && argument.length > 2 -> {
                    resetBranch = argument.substring(2)
                }
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("worktree")
                argument.startsWith("-") -> unknownOption("worktree add", argument)
                else -> positional.add(argument)
            }
            index++
        }
        if (createBranch != null && resetBranch != null) {
            throw CliFailure("options '-b' and '-B' cannot be used together")
        }
        if (detach && (createBranch != null || resetBranch != null)) {
            throw CliFailure("options '-b'/'-B' and '--detach' cannot be used together")
        }
        if (positional.isEmpty()) {
            throw CliFailure("you must specify a path")
        }
        if (positional.size > 2) {
            throw CliFailure("too many arguments")
        }
        val pathArg = positional[0]
        val startArg = positional.getOrNull(1)
        val targetPath = host.normalizePath(host.resolvePath(workDir, pathArg))
        val defaultName = host.fileName(targetPath)
            ?: throw CliFailure("invalid worktree path: $pathArg")

        val repository = openRepository(host, workDir, gitDirOption)
        val refs = repository.refDatabase
        val parser = RevisionParser(repository)
        val ident = reflogIdentity(host, repository)

        var branchName: String? = null
        var create = false
        var reset = false
        var targetId: ObjectId? = null
        var startDisplay = startArg ?: "HEAD"
        var oldBranchId: ObjectId? = null
        var deferredPreparing: String? = null

        fun addFailure(message: String, code: Int = 128): Int {
            err.line("fatal: $message")
            return code
        }

        fun branchNameInvalid(name: String): Boolean =
            !refs.isValidRefName("refs/heads/$name")

        when {
            createBranch != null || resetBranch != null -> {
                val name = createBranch ?: resetBranch!!
                branchName = name
                create = createBranch != null
                reset = resetBranch != null
                oldBranchId = refs.resolve("refs/heads/$name")
                if (branchNameInvalid(name)) {
                    if (!quiet) err.line("Preparing worktree (new branch '$name')")
                    err.line("fatal: '$name' is not a valid branch name")
                    err.line("hint: Disable this message with \"kgit config set " +
                        "advice.refSyntax false\"")
                    return 255
                }
                if (create && oldBranchId != null) {
                    if (!quiet) err.line("Preparing worktree (new branch '$name')")
                    return addFailure("a branch named '$name' already exists", 255)
                }
                targetId = try {
                    parser.resolveCommit(startArg ?: "HEAD")
                } catch (_: IllegalArgumentException) {
                    if (!quiet) err.line("Preparing worktree (new branch '$name')")
                    return addFailure("invalid reference: $startDisplay")
                }
                if (reset && oldBranchId != null) {
                    deferredPreparing =
                        "Preparing worktree (resetting branch '$name'; " +
                            "was at ${abbreviate(repository, oldBranchId, 7)})"
                } else if (!quiet) {
                    err.line("Preparing worktree (new branch '$name')")
                }
            }
            detach -> {
                if (!quiet) {
                    val id = try {
                        parser.resolveCommit(startArg ?: "HEAD")
                    } catch (_: IllegalArgumentException) {
                        return addFailure("invalid reference: $startDisplay")
                    }
                    err.line(
                        "Preparing worktree (detached HEAD ${abbreviate(repository, id, 7)})"
                    )
                    targetId = id
                } else {
                    targetId = try {
                        parser.resolveCommit(startArg ?: "HEAD")
                    } catch (_: IllegalArgumentException) {
                        return addFailure("invalid reference: $startDisplay")
                    }
                }
            }
            startArg != null -> {
                val localBranch = refs.resolve("refs/heads/$startArg")
                if (localBranch != null) {
                    branchName = startArg
                    oldBranchId = localBranch
                    targetId = try {
                        parser.peelToCommit(localBranch, startArg)
                    } catch (_: IllegalArgumentException) {
                        return addFailure("'$startArg' is not a commit")
                    }
                    if (!quiet) err.line("Preparing worktree (checking out '$startArg')")
                } else {
                    targetId = try {
                        parser.resolveCommit(startArg)
                    } catch (_: IllegalArgumentException) {
                        return addFailure("invalid reference: $startArg")
                    }
                    if (!quiet) {
                        err.line(
                            "Preparing worktree (detached HEAD " +
                                "${abbreviate(repository, targetId!!, 7)})"
                        )
                    }
                }
            }
            else -> {
                val existing = refs.resolve("refs/heads/$defaultName")
                if (existing != null) {
                    branchName = defaultName
                    oldBranchId = existing
                    startDisplay = "HEAD"
                    targetId = try {
                        parser.peelToCommit(existing, defaultName)
                    } catch (_: IllegalArgumentException) {
                        return addFailure("'$defaultName' is not a commit")
                    }
                    if (!quiet) {
                        err.line("Preparing worktree (checking out '$defaultName')")
                    }
                } else {
                    branchName = defaultName
                    create = true
                    startDisplay = "HEAD"
                    if (branchNameInvalid(defaultName)) {
                        if (!quiet) err.line("Preparing worktree (new branch '$defaultName')")
                        err.line("fatal: '$defaultName' is not a valid branch name")
                        err.line("hint: Disable this message with \"kgit config set " +
                            "advice.refSyntax false\"")
                        return 255
                    }
                    targetId = repository.headCommitId()
                    if (targetId == null) {
                        if (!quiet) {
                            err.line("No possible source branch, inferring '--orphan'")
                        }
                    }
                    if (!quiet) {
                        err.line("Preparing worktree (new branch '$defaultName')")
                    }
                }
            }
        }

        val currentBranch = branchName
        if (currentBranch != null && !force) {
            val inUse = worktreeBranchInUse(host, repository, currentBranch)
            if (inUse != null) {
                return addFailure(
                    "'$currentBranch' is already used by worktree at '${inUse.first}'"
                )
            }
        }
        if (!quiet) deferredPreparing?.let { err.line(it) }

        // Create or reset the branch before HEAD starts pointing at it.
        if (branchName != null && (create || reset)) {
            if (targetId != null) {
                refs.update("refs/heads/$branchName", targetId)
                if (oldBranchId == null || oldBranchId != targetId) {
                    val message = if (reset) {
                        "branch: Reset to $startDisplay"
                    } else {
                        "branch: Created from $startDisplay"
                    }
                    ReflogWriter(repository.gitDir, repository.config).append(
                        "refs/heads/$branchName",
                        oldBranchId ?: ObjectId.ZERO,
                        targetId,
                        ident,
                        message
                    )
                }
            }
        }

        if (host.pathExists(targetPath)) {
            if (!host.isDirectory(targetPath) || host.listDirectory(targetPath).isNotEmpty()) {
                return addFailure("'$targetPath' already exists")
            }
        }

        val root = worktreesRoot(host, repository)
        host.createDirectories(root)
        var id = host.fileName(targetPath) ?: "worktree"
        var suffix = 0
        while (host.pathExists("$root/$id")) {
            suffix++
            id = (host.fileName(targetPath) ?: "worktree") + suffix
        }
        val metadataPath = "$root/$id"
        val metadataStore = host.fileStore(metadataPath)
        val dotGitPath = "$targetPath/.git"
        metadataStore.write("gitdir", "$dotGitPath\n".encodeToByteArray())
        metadataStore.write("commondir", "../..\n".encodeToByteArray())
        val headText = if (branchName != null) {
            "ref: refs/heads/$branchName\n"
        } else {
            (targetId ?: ObjectId.ZERO).name() + "\n"
        }
        metadataStore.write("HEAD", headText.encodeToByteArray())
        if (repository.config.getBoolean("extensions", null, "worktreeConfig") == true) {
            val sourceConfig = host.resolvePath(
                host.gitDirPath(repository),
                "config.worktree"
            )
            val content = if (host.isRegularFile(sourceConfig)) {
                host.readFile(sourceConfig)
            } else {
                ByteArray(0)
            }
            metadataStore.write("config.worktree", content)
        }

        var createdDirectory = false
        return try {
            if (!host.pathExists(targetPath)) {
                host.createDirectories(targetPath)
                createdDirectory = true
            }
            host.writeText(
                dotGitPath,
                "gitdir: $metadataPath\n"
            )
            val linked = host.openRepositoryAt(targetPath)
            if (targetId != null && !noCheckout) {
                val raw = linked.objectDatabase.readRaw(targetId)
                val commit = Commit.parse(raw.data)
                val transaction = WorktreeUpdater(linked).updateToTreeWithRollback(
                    commit.tree,
                    WorktreeUpdatePolicy(force = true)
                )
                transaction.commit()
                linked.writeReflog("HEAD", ObjectId.ZERO, targetId, ident, "")
                if (branchName != null) {
                    linked.writeReflog(
                        "HEAD",
                        targetId,
                        targetId,
                        ident,
                        "reset: moving to HEAD"
                    )
                }
                linked.gitDir.write(
                    "ORIG_HEAD",
                    (targetId.name() + "\n").encodeToByteArray()
                )
            } else if (targetId != null) {
                DirCache(emptyList()).write(linked.gitDir, "index")
                linked.writeReflog("HEAD", ObjectId.ZERO, targetId, ident, "")
            } else {
                DirCache(emptyList()).write(linked.gitDir, "index")
            }
            if (!quiet && !noCheckout && targetId != null) {
                val raw = linked.objectDatabase.readRaw(targetId)
                val commit = Commit.parse(raw.data)
                out.line(
                    "HEAD is now at ${abbreviate(repository, targetId, 7)} " +
                        CommitMessage.subject(commit.messageBytes)
                )
            }
            0
        } catch (failure: Throwable) {
            runCatching { host.deleteRecursively(metadataPath) }
            if (createdDirectory) runCatching { host.deleteRecursively(targetPath) }
            err.line("fatal: ${failure.message ?: "unable to create worktree"}")
            128
        }
    }

    private fun worktreeRecords(
        host: CliHost,
        repository: Repository
    ): List<Pair<Boolean, LinkedWorktreeInfo>> {
        val common = commonDirPath(host, repository)
        val bare = repository.config.getBoolean("core", null, "bare") == true
        val mainPath = if (bare) common else mainWorktreePath(host, repository)
        val (headId, branch, detached) = readWorktreeHead(host, repository, "$common/HEAD")
        val main = LinkedWorktreeInfo(
            metadataPath = common,
            path = mainPath,
            headId = headId,
            branch = branch,
            detached = detached,
            locked = null
        )
        return listOf(true to main) +
            linkedWorktrees(host, repository).map { false to it }
    }

    private fun worktreeList(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var porcelain = false
        var verbose = false
        for (argument in args) {
            when (argument) {
                "--porcelain" -> porcelain = true
                "-v", "--verbose" -> verbose = true
                "-h", "--help" -> throw HelpRequested("worktree")
                else -> unknownOption("worktree list", argument)
            }
        }
        if (verbose && porcelain) {
            err.line("fatal: options '--verbose' and '--porcelain' cannot be used together")
            return 128
        }
        val repository = openRepository(host, workDir, gitDirOption)
        val allRecords = worktreeRecords(host, repository)
        val records = listOfNotNull(allRecords.firstOrNull { it.first }) +
            allRecords.filterNot { it.first }.sortedBy { it.second.path ?: "" }
        if (porcelain) {
            for ((isMain, record) in records) {
                out.line("worktree ${record.path}")
                val bare = isMain &&
                    repository.config.getBoolean("core", null, "bare") == true
                if (bare) {
                    out.line("bare")
                } else {
                    out.line("HEAD ${(record.headId ?: ObjectId.ZERO).name()}")
                    when {
                        record.branch != null -> out.line("branch refs/heads/${record.branch}")
                        record.detached -> out.line("detached")
                    }
                    record.locked?.let { reason ->
                        if (reason.isEmpty()) out.line("locked") else out.line("locked $reason")
                    }
                    record.prunableReason?.let { out.line("prunable $it") }
                }
                out.line("")
            }
            return 0
        }
        val width = records.maxOfOrNull { it.second.path?.length ?: 0 } ?: 0
        for ((isMain, record) in records) {
            val path = record.path ?: continue
            val bare = isMain && repository.config.getBoolean("core", null, "bare") == true
            if (bare) {
                out.line(path.padEnd(width) + " (bare)")
            } else {
                val marker = when {
                    record.branch != null -> "[${record.branch}]"
                    record.detached -> "(detached HEAD)"
                    else -> ""
                }
                val id = (record.headId ?: ObjectId.ZERO).name().take(7)
                val suffix = if (verbose) {
                    ""
                } else {
                    buildString {
                        if (record.locked != null) append(" locked")
                        if (record.prunableReason != null) append(" prunable")
                    }
                }
                out.line(path.padEnd(width) + " " + id.padEnd(7) + " " + marker + suffix)
                if (verbose) {
                    record.locked?.let { reason ->
                        if (reason.isEmpty()) out.line("\tlocked")
                        else out.line("\tlocked: $reason")
                    }
                    record.prunableReason?.let { out.line("\tprunable: $it") }
                }
            }
        }
        return 0
    }

    private fun readGitDirFileTarget(host: CliHost, dotGitPath: String): String? {
        if (!host.isRegularFile(dotGitPath)) return null
        val line = try {
            host.readText(dotGitPath).lineSequence().firstOrNull()?.trim()
        } catch (_: Exception) {
            null
        } ?: return null
        if (!line.startsWith("gitdir:")) return null
        val value = line.substring("gitdir:".length).trim()
        if (value.isEmpty()) return null
        val parent = host.parentPath(dotGitPath) ?: return null
        return host.normalizePath(host.resolvePath(parent, value))
    }

    private fun repairAllWorktrees(
        host: CliHost,
        repository: Repository,
        err: Output
    ) {
        val root = worktreesRoot(host, repository)
        if (!host.isDirectory(root)) return
        for (name in host.listDirectory(root)) {
            val metadata = "$root/$name"
            val gitdirFile = "$metadata/gitdir"
            if (!host.isRegularFile(gitdirFile)) continue
            val dotGitPath = try {
                host.readText(gitdirFile).trim()
            } catch (_: Exception) {
                continue
            }
            if (dotGitPath.isEmpty()) continue
            val worktreePath = host.parentPath(dotGitPath) ?: continue
            if (!host.isDirectory(worktreePath)) continue
            val expected = host.normalizePath(dotGitPath)
            val current = readGitDirFileTarget(host, dotGitPath)
            if (current == null || !host.isSamePath(current, metadata)) {
                host.writeText(dotGitPath, "gitdir: $metadata\n")
                err.line("repair: .git file broken: $worktreePath")
            }
        }
    }

    private fun worktreeMove(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        err: Output,
        host: CliHost
    ): Int {
        var force = 0
        val positional = mutableListOf<String>()
        var afterTerminator = false
        for (argument in args) {
            if (afterTerminator) {
                positional.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-f" || argument == "--force" -> force++
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("worktree")
                argument.startsWith("-") -> unknownOption("worktree move", argument)
                else -> positional.add(argument)
            }
        }
        if (positional.size != 2) throw CliFailure("you must specify exactly two paths")
        val sourceArg = positional[0]
        val destinationArg = positional[1]
        val source = host.normalizePath(host.resolvePath(workDir, sourceArg))
        val destination = host.normalizePath(host.resolvePath(workDir, destinationArg))
        val repository = openRepository(host, workDir, gitDirOption)
        val records = worktreeRecords(host, repository)
        val mainRecord = records.firstOrNull { it.first }?.second
        if (mainRecord?.path != null && host.isSamePath(mainRecord.path, source)) {
            err.line("fatal: '$sourceArg' is a main working tree")
            return 128
        }
        val record = records.firstOrNull { !it.first && it.second.path != null &&
            host.isSamePath(it.second.path!!, source) }?.second
        if (record == null) {
            err.line("fatal: '$sourceArg' is not a working tree")
            return 128
        }
        if (!host.pathExists(source) || !host.isRegularFile("$source/.git")) {
            err.line(
                "fatal: validation failed, cannot move working tree: " +
                    "'$source/.git' does not exist"
            )
            return 128
        }
        if (record.locked != null && force < 2) {
            if (record.locked.isNotEmpty()) {
                err.line(
                    "fatal: cannot move a locked working tree, " +
                        "lock reason: ${record.locked}"
                )
            } else {
                err.line("fatal: cannot move a locked working tree;")
            }
            err.line("use 'move -f -f' to override or unlock first")
            return 128
        }
        val finalDestination = if (host.isDirectory(destination)) {
            "$destination/${host.fileName(source)}"
        } else {
            destination
        }
        if (host.pathExists(finalDestination)) {
            err.line("fatal: '$finalDestination' already exists")
            return 128
        }
        if (host.pathStartsWith(finalDestination, source)) {
            err.line(
                "fatal: failed to move '$source' to '$finalDestination': Invalid argument"
            )
            return 128
        }
        val parent = host.parentPath(finalDestination)
        if (parent != null && !host.isDirectory(parent)) {
            err.line(
                "fatal: failed to move '$source' to '$finalDestination': " +
                    "No such file or directory"
            )
            return 128
        }
        try {
            host.atomicMove(source, finalDestination, replaceExisting = false)
        } catch (failure: Exception) {
            err.line(
                "fatal: failed to move '$source' to '$finalDestination': " +
                    (failure.message ?: "move failed")
            )
            return 128
        }
        try {
            host.writeText(
                "${record.metadataPath}/gitdir",
                "$finalDestination/.git\n"
            )
        } catch (failure: Exception) {
            runCatching { host.atomicMove(finalDestination, source, false) }
            err.line("fatal: failed to update worktree metadata: ${failure.message}")
            return 128
        }
        return 0
    }

    private fun worktreeRepair(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        err: Output,
        host: CliHost
    ): Int {
        val paths = mutableListOf<String>()
        var afterTerminator = false
        for (argument in args) {
            when {
                afterTerminator -> paths.add(argument)
                argument == "--" -> afterTerminator = true
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("worktree")
                argument.startsWith("-") -> unknownOption("worktree repair", argument)
                else -> paths.add(argument)
            }
        }
        val repository = openRepository(host, workDir, gitDirOption)
        if (paths.isEmpty()) {
            repairAllWorktrees(host, repository, err)
            return 0
        }
        val root = worktreesRoot(host, repository)
        val metadataEntries = if (!host.isDirectory(root)) {
            emptyList()
        } else {
            host.listDirectory(root).sorted().mapNotNull { name ->
                val metadata = "$root/$name"
                if (!host.isDirectory(metadata)) return@mapNotNull null
                val target = try {
                    host.readText("$metadata/gitdir").trim()
                } catch (_: Exception) {
                    null
                }
                metadata to target
            }
        }
        val mainPath = mainWorktreePath(host, repository)
        val common = commonDirPath(host, repository)
        val commonMoved = metadataEntries.any { (metadata, target) ->
            if (target == null || !host.isRegularFile(target)) return@any false
            val actual = readGitDirFileTarget(host, target) ?: return@any false
            host.fileName(actual) == host.fileName(metadata) &&
                actual.replace('\\', '/').contains("/worktrees/") &&
                !host.pathStartsWith(actual, root)
        }
        if (commonMoved) repairAllWorktrees(host, repository, err)
        var exitCode = 0
        for (rawPath in paths) {
            val path = host.normalizePath(host.resolvePath(workDir, rawPath))
            if (host.isSamePath(path, mainPath) || host.isSamePath(path, common)) {
                repairAllWorktrees(host, repository, err)
                continue
            }
            if (!host.isDirectory(path)) {
                err.line("error: not a valid path: $path")
                exitCode = 1
                continue
            }
            val dotGitPath = "$path/.git"
            val dotGitTarget = readGitDirFileTarget(host, dotGitPath)
            var metadata = dotGitTarget?.takeIf {
                host.isDirectory(it) && host.pathStartsWith(it, root)
            }
            if (metadata == null) {
                metadata = metadataEntries.firstOrNull { (_, target) ->
                    target != null && host.parentPath(target)?.let {
                        host.isSamePath(it, path)
                    } == true
                }?.first
            }
            if (metadata == null) {
                metadata = metadataEntries.firstOrNull { (meta, _) ->
                    host.fileName(meta) == host.fileName(path)
                }?.first
            }
            if (metadata == null && dotGitTarget != null) {
                val name = host.fileName(dotGitTarget)
                if (name != null && host.isDirectory("$root/$name")) {
                    metadata = "$root/$name"
                }
            }
            if (metadata == null) {
                err.line("error: not a valid path: $path")
                exitCode = 1
                continue
            }

            val metadataGitdir = "$metadata/gitdir"
            val expected = "$path/.git"
            val recorded = try {
                host.readText(metadataGitdir).trim()
            } catch (_: Exception) {
                null
            }
            if (recorded == null || !host.isSamePath(recorded, expected)) {
                host.writeText(metadataGitdir, "$expected\n")
                err.line("repair: gitdir incorrect: $metadataGitdir")
            }

            var brokenReason: String? = null
            val currentTarget = readGitDirFileTarget(host, dotGitPath)
            if (!host.isRegularFile(dotGitPath)) {
                brokenReason = ".git file broken"
            } else if (currentTarget == null || !host.isSamePath(currentTarget, metadata)) {
                brokenReason = ".git file does not reference a repository"
            }
            if (brokenReason != null) {
                err.line("error: unable to locate repository; $brokenReason: $dotGitPath")
                host.writeText(dotGitPath, "gitdir: $metadata\n")
                err.line("repair: .git file broken: $path")
                exitCode = 1
            }
        }
        return exitCode
    }

    private fun findWorktree(
        host: CliHost,
        repository: Repository,
        target: String
    ): Pair<Boolean, LinkedWorktreeInfo>? =
        worktreeRecords(host, repository).firstOrNull { (_, record) ->
            record.path != null && host.isSamePath(record.path, target)
        }

    private fun worktreeRemove(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        err: Output,
        host: CliHost
    ): Int {
        var force = 0
        val positional = mutableListOf<String>()
        var afterTerminator = false
        for (argument in args) {
            if (afterTerminator) {
                positional.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-f" || argument == "--force" -> force++
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("worktree")
                argument.startsWith("-") -> unknownOption("worktree remove", argument)
                else -> positional.add(argument)
            }
        }
        if (positional.size != 1) throw CliFailure("you must specify exactly one path")
        val argument = positional[0]
        val target = host.normalizePath(host.resolvePath(workDir, argument))
        val repository = openRepository(host, workDir, gitDirOption)
        val found = findWorktree(host, repository, target)
        if (found == null) {
            err.line("fatal: '$argument' is not a working tree")
            return 128
        }
        val (isMain, record) = found
        if (isMain) {
            err.line("fatal: '$argument' is a main working tree")
            return 128
        }
        if (record.locked != null && force < 2) {
            if (record.locked.isNotEmpty()) {
                err.line(
                    "fatal: cannot remove a locked working tree, " +
                        "lock reason: ${record.locked}"
                )
                err.line("use 'remove -f -f' to override or unlock first")
            } else {
                err.line("fatal: cannot remove a locked working tree;")
                err.line("use 'remove -f -f' to override or unlock first")
            }
            return 128
        }
        val path = record.path ?: run {
            err.line("fatal: '$argument' is not a working tree")
            return 128
        }
        if (!host.pathExists(path)) {
            err.line("fatal: '$argument' is not a working tree")
            return 128
        }
        if (force == 0) {
            val dirty = try {
                val linked = host.openRepositoryAt(path)
                val status = StatusService(linked).compute()
                status.changed.isNotEmpty() || status.untracked.isNotEmpty()
            } catch (_: Exception) {
                true
            }
            if (dirty) {
                err.line(
                    "fatal: '$argument' contains modified or untracked files, " +
                        "use --force to delete it"
                )
                return 128
            }
        }
        host.deleteRecursively(path)
        host.deleteRecursively(record.metadataPath)
        return 0
    }

    private fun worktreePrune(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        err: Output,
        host: CliHost
    ): Int {
        var dryRun = false
        var verbose = false
        var expireValue: String? = null
        var afterTerminator = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                usageFailure("worktree", exitCode = 129)
            }
            when {
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("worktree")
                argument == "-n" || argument == "--dry-run" -> dryRun = true
                argument == "-v" || argument == "--verbose" -> verbose = true
                argument == "--expire" -> {
                    val value = args.getOrNull(index + 1)
                    if (value == null) {
                        err.line("error: option `expire' requires a value")
                        return 129
                    }
                    expireValue = value
                    index++
                }
                argument.startsWith("--expire=") ->
                    expireValue = argument.substringAfter('=')
                argument == "--" -> afterTerminator = true
                argument.startsWith("-") -> unknownOption("worktree prune", argument)
                else -> usageFailure("worktree", exitCode = 129)
            }
            index++
        }
        val now = host.currentEpochSeconds()
        val cutoff = try {
            if (expireValue == null) now else parseWorktreeExpire(expireValue!!, now)
        } catch (_: IllegalArgumentException) {
            err.line("fatal: malformed expiration date '$expireValue'")
            return 128
        }
        val repository = openRepository(host, workDir, gitDirOption)
        val root = worktreesRoot(host, repository)
        if (!host.isDirectory(root)) return 0
        for (name in host.listDirectory(root)) {
            val metadata = "$root/$name"
            if (!host.isDirectory(metadata)) continue
            if (host.pathExists("$metadata/locked")) continue
            val dotGitPath = try {
                host.readText("$metadata/gitdir").trim()
            } catch (_: Exception) {
                null
            }
            val reason = when {
                dotGitPath.isNullOrEmpty() -> "gitdir file does not exist"
                !host.pathExists(dotGitPath) ->
                    "gitdir file points to non-existent location"
                else -> null
            } ?: continue
            if (cutoff == null) continue
            if (cutoff != 0L) {
                val timestamp = try {
                    host.fileStore(metadata).lastModified("") / 1000
                } catch (_: Exception) {
                    Long.MAX_VALUE
                }
                if (timestamp > cutoff) continue
            }
            if (dryRun || verbose) {
                err.line("Removing worktrees/$name: $reason")
            }
            if (!dryRun) host.deleteRecursively(metadata)
        }
        if (!dryRun && host.isDirectory(root) && host.listDirectory(root).isEmpty()) {
            host.deleteRecursively(root)
        }
        return 0
    }

    /**
     * Parses `worktree prune --expire` values. A `null` result means `never`.
     * Zero is Git's "expire everything" spelling for `0` / `@0`.
     */
    private fun parseWorktreeExpire(value: String, now: Long): Long? {
        val normalized = value.trim()
        if (normalized.isEmpty()) throw IllegalArgumentException("empty")
        val lowered = normalized.lowercase()
        if (lowered == "never") return null
        if (lowered == "now" || lowered == "all") return now
        if (lowered == "0" || lowered == "@0") return 0L
        if (lowered.startsWith("@")) {
            val epoch = lowered.substring(1).toLongOrNull()
                ?: throw IllegalArgumentException("bad epoch")
            return epoch
        }
        val numeric = lowered.toLongOrNull()
        if (numeric != null) return numeric
        val relative = lowered.replace('.', ' ').split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        if (relative.size >= 3 && relative.last() == "ago") {
            val amount = relative[0].toLongOrNull()
                ?: throw IllegalArgumentException("bad amount")
            val seconds = when (relative[1].removeSuffix("s")) {
                "second" -> 1L
                "minute" -> 60L
                "hour" -> 60L * 60
                "day" -> 24L * 60 * 60
                "week" -> 7L * 24 * 60 * 60
                "month" -> 30L * 24 * 60 * 60
                "year" -> 365L * 24 * 60 * 60
                else -> throw IllegalArgumentException("bad unit")
            }
            return now - amount * seconds
        }
        return try {
            val dateValue = if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(normalized)) {
                "$normalized 00:00:00"
            } else {
                normalized
            }
            GitDate.parse(dateValue, 0).epochSeconds
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("bad date")
        }
    }

    private fun worktreeLock(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        err: Output,
        host: CliHost,
        lock: Boolean
    ): Int {
        var reason: String? = null
        val positional = mutableListOf<String>()
        var afterTerminator = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                positional.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--reason" && lock -> {
                    reason = args.getOrNull(index + 1)
                        ?: throw CliFailure("option '--reason' requires a value")
                    index++
                }
                argument.startsWith("--reason=") && lock ->
                    reason = argument.substringAfter('=')
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("worktree")
                argument.startsWith("-") -> unknownOption("worktree lock", argument)
                else -> positional.add(argument)
            }
            index++
        }
        if (positional.size != 1) throw CliFailure("you must specify exactly one path")
        val argument = positional[0]
        val target = host.normalizePath(host.resolvePath(workDir, argument))
        val repository = openRepository(host, workDir, gitDirOption)
        val found = findWorktree(host, repository, target)
        if (found == null) {
            err.line("fatal: '$argument' is not a working tree")
            return 128
        }
        val (isMain, record) = found
        if (isMain) {
            err.line("fatal: '$argument' is a main working tree")
            return 128
        }
        val lockedPath = "${record.metadataPath}/locked"
        if (lock) {
            host.writeText(lockedPath, if (reason.isNullOrEmpty()) "" else "$reason\n")
        } else {
            if (!host.pathExists(lockedPath)) {
                err.line("fatal: '$argument' is not locked")
                return 128
            }
            host.deleteRecursively(lockedPath)
        }
        return 0
    }

    private fun commandPush(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var quiet = false
        var dryRun = false
        var force = false
        var all = false
        var tags = false
        var delete = false
        var setUpstream = false
        val positional = mutableListOf<String>()
        var afterTerminator = false
        for (argument in args) {
            if (afterTerminator) {
                positional.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "-n" || argument == "--dry-run" -> dryRun = true
                argument == "-f" || argument == "--force" -> force = true
                argument == "--all" -> all = true
                argument == "--tags" -> tags = true
                argument == "-d" || argument == "--delete" -> delete = true
                argument == "-u" || argument == "--set-upstream" -> setUpstream = true
                argument == "--no-verify" -> Unit
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("push")
                argument.startsWith("-") && !argument.startsWith("--") &&
                    argument.length > 2 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            'q' -> quiet = true
                            'n' -> dryRun = true
                            'f' -> force = true
                            'd' -> delete = true
                            'u' -> setUpstream = true
                            'h' -> throw HelpRequested("push")
                            else -> unknownOption("push", "-$flag")
                        }
                    }
                }
                argument.startsWith("-") -> unknownOption("push", argument)
                else -> positional.add(argument)
            }
        }
        if (all && tags) {
            throw CliFailure("options '--tags' and '--all/--branches' cannot be used together")
        }
        val repository = openRepository(host, workDir, gitDirOption)
        val currentBranch = repository.headBranchName()
        val explicitRemote = positional.firstOrNull()
        val configuredRemote = currentBranch?.let {
            repository.config.getString("branch", it, "remote")
        }
        val remoteName: String?
        val remoteUrl: String
        val refspecs: List<String>
        if (explicitRemote == null) {
            remoteName = configuredRemote ?: "origin"
            remoteUrl = repository.config.getString("remote", remoteName, "url")
                ?: run {
                    err.line("fatal: No configured push destination.")
                    return 128
                }
            refspecs = emptyList()
        } else {
            val configuredUrl = repository.config.getString("remote", explicitRemote, "url")
            if (configuredUrl != null) {
                remoteName = explicitRemote
                remoteUrl = configuredUrl
                refspecs = positional.drop(1)
            } else {
                remoteName = null
                remoteUrl = explicitRemote
                refspecs = positional.drop(1)
            }
        }
        val fileTargetPath = localPathFromFileUrl(host, remoteUrl, workDir)
        if (fileTargetPath == null &&
            (remoteUrl.contains("://") || remoteUrl.startsWith("git@"))
        ) {
            err.line("fatal: network transport is not supported: $remoteUrl")
            return 128
        }
        val targetPath = fileTargetPath ?: if (remoteUrl.startsWith("/")) {
            remoteUrl
        } else {
            host.resolvePath(workDir, remoteUrl)
        }
        val target = try {
            host.openRepositoryAt(targetPath)
        } catch (_: Exception) {
            err.line("fatal: '$remoteUrl' does not appear to be a git repository")
            err.line("fatal: Could not read from remote repository.")
            return 128
        }
        val result = PushService(
            local = repository,
            target = target,
            remoteName = remoteName,
            remoteUrl = remoteUrl,
            ident = reflogIdentity(host, repository)
        ).push(
            PushOptions(
                remoteName = remoteName,
                remoteUrl = remoteUrl,
                refspecs = refspecs,
                all = all,
                tags = tags,
                delete = delete,
                force = force,
                dryRun = dryRun,
                quiet = quiet,
                setUpstream = setUpstream
            )
        )
        for (line in result.stdout) out.line(line)
        for (line in result.stderr) err.line(line)
        return result.exitCode
    }

    private fun commandFsck(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var showRoot = false
        var showTags = false
        var showUnreachable = false
        var showDangling = true
        var includeReflogs = true
        var lostFound = false
        var checkReferences = true
        var afterTerminator = false
        val objectArguments = mutableListOf<String>()
        for (argument in args) {
            if (afterTerminator) {
                objectArguments.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--root" -> showRoot = true
                argument == "--tags" -> showTags = true
                argument == "--unreachable" -> showUnreachable = true
                argument == "--dangling" -> showDangling = true
                argument == "--no-dangling" -> showDangling = false
                argument == "--reflogs" -> includeReflogs = true
                argument == "--no-reflogs" -> includeReflogs = false
                argument == "--lost-found" -> {
                    lostFound = true
                    includeReflogs = false
                }
                argument == "--references" -> checkReferences = true
                argument == "--no-references" -> checkReferences = false
                argument == "--strict" || argument == "--full" ||
                    argument == "--no-full" || argument == "--no-progress" ||
                    argument == "--progress" || argument == "--cache" ||
                    argument == "--connectivity-only" ||
                    argument == "--name-objects" || argument == "--no-name-objects" ->
                    Unit
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("fsck")
                argument.startsWith("-") -> unknownOption("fsck", argument)
                else -> objectArguments.add(argument)
            }
        }
        val repository = openRepository(host, workDir, gitDirOption)
        val parser = RevisionParser(repository)
        val resolvedObjects = ArrayList<ObjectId>()
        for (argument in objectArguments) {
            val id = try {
                parser.resolve(argument)
            } catch (_: Exception) {
                err.line("error: invalid parameter: expected sha1, got '$argument'")
                return 1
            }
            resolvedObjects.add(id)
        }
        val result = try {
            FsckService(repository).check(
                FsckOptions(
                    showRoot = showRoot,
                    showTags = showTags,
                    showUnreachable = showUnreachable,
                    showDangling = showDangling,
                    includeReflogs = includeReflogs,
                    lostFound = lostFound,
                    objectArguments = resolvedObjects
                )
            )
        } catch (failure: IndexCorruptException) {
            err.line("fatal: .git/index: ${failure.message}")
            return 128
        }
        for (line in result.stdout) out.line(line)
        for (line in result.stderr) err.line(line)
        return result.exitCode
    }

    private fun commandDescribe(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var includeTags = false
        var includeAll = false
        var long = false
        var always = false
        var firstParent = false
        var exactMatch = false
        var dirtyRequested = false
        var dirtyMark = "-dirty"
        var abbrev = 7
        val matches = mutableListOf<String>()
        val excludes = mutableListOf<String>()
        val commits = mutableListOf<String>()
        var afterTerminator = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                commits.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--tags" -> includeTags = true
                argument == "--all" -> includeAll = true
                argument == "--long" -> long = true
                argument == "--always" -> always = true
                argument == "--first-parent" -> firstParent = true
                argument == "--exact-match" -> exactMatch = true
                argument == "--dirty" -> dirtyRequested = true
                argument.startsWith("--dirty=") -> {
                    dirtyRequested = true
                    dirtyMark = argument.substringAfter('=')
                }
                argument == "--abbrev" -> {
                    abbrev = requiredOptionValue(args, index, argument).toIntOrNull()
                        ?: throw CliFailure("invalid abbrev")
                    index++
                }
                argument.startsWith("--abbrev=") -> {
                    abbrev = argument.substringAfter('=').toIntOrNull()
                        ?: throw CliFailure("invalid abbrev")
                }
                argument == "--match" -> {
                    matches.add(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--match=") ->
                    matches.add(argument.substringAfter('='))
                argument == "--exclude" -> {
                    excludes.add(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--exclude=") ->
                    excludes.add(argument.substringAfter('='))
                argument == "--candidates" -> {
                    requiredOptionValue(args, index, argument)
                    index++
                }
                argument.startsWith("--candidates=") -> Unit
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("describe")
                argument.startsWith("-") -> unknownOption("describe", argument)
                else -> commits.add(argument)
            }
            index++
        }
        if (abbrev < 4) abbrev = 4
        if (dirtyRequested && commits.isNotEmpty()) {
            throw CliFailure("option '--dirty' and commit-ishes cannot be used together")
        }
        val repository = openWorkTreeRepository(host, workDir, gitDirOption)
        val parser = RevisionParser(repository)
        val database = repository.refDatabase
        val objects = repository.objectDatabase

        fun peelToCommit(id: ObjectId): ObjectId? {
            var current = id
            repeat(16) {
                if (!objects.has(current)) return null
                val raw = objects.readRaw(current)
                when (raw.type) {
                    ObjectType.COMMIT -> return current
                    ObjectType.TAG -> current = Tag.parse(raw.data).objectId
                    else -> return null
                }
            }
            return null
        }

        data class Candidate(
            val shortName: String,
            val commit: ObjectId,
            val taggerDate: Long,
            val annotated: Boolean
        )

        val candidates = ArrayList<Candidate>()
        val hasLightweightTag = database.list("refs/tags/").any {
            val raw = database.resolve(it.name)?.let { id -> objects.readRaw(id) }
            raw?.type != ObjectType.TAG
        }
        if (includeAll) {
            for (ref in database.list("refs/")) {
                val id = database.resolve(ref.name) ?: continue
                val raw = objects.readRaw(id)
                val commit = peelToCommit(id) ?: continue
                candidates.add(
                    Candidate(
                        ref.name.removePrefix("refs/"),
                        commit,
                        if (raw.type == ObjectType.TAG) {
                            Tag.parse(raw.data).tagger?.whenSeconds ?: 0L
                        } else {
                            0L
                        },
                        raw.type == ObjectType.TAG
                    )
                )
            }
        } else {
            for (ref in database.list("refs/tags/")) {
                val id = database.resolve(ref.name) ?: continue
                val raw = objects.readRaw(id)
                val annotated = raw.type == ObjectType.TAG
                if (!annotated && !includeTags) continue
                val commit = peelToCommit(id) ?: continue
                candidates.add(
                    Candidate(
                        ref.name.removePrefix("refs/tags/"),
                        commit,
                        if (annotated) Tag.parse(raw.data).tagger?.whenSeconds ?: 0L else 0L,
                        annotated
                    )
                )
            }
        }
        val filtered = candidates.filter { candidate ->
            val included = matches.isEmpty() ||
                matches.any { WildMatch.matches(it, candidate.shortName) }
            included && excludes.none { WildMatch.matches(it, candidate.shortName) }
        }

        fun ancestors(start: ObjectId): Set<ObjectId> {
            val seen = HashSet<ObjectId>()
            val pending = ArrayList<ObjectId>()
            pending.add(start)
            while (pending.isNotEmpty()) {
                val id = pending.removeAt(pending.lastIndex)
                if (!seen.add(id)) continue
                val raw = objects.readRaw(id)
                if (raw.type != ObjectType.COMMIT) continue
                for (parent in Commit.parse(raw.data).parents) pending.add(parent)
            }
            return seen
        }

        fun firstParentChain(start: ObjectId): List<ObjectId> {
            val chain = ArrayList<ObjectId>()
            var current: ObjectId? = start
            while (current != null) {
                chain.add(current)
                val raw = objects.readRaw(current)
                if (raw.type != ObjectType.COMMIT) break
                current = Commit.parse(raw.data).parents.firstOrNull()
            }
            return chain
        }

        val targets = if (commits.isEmpty()) listOf("HEAD") else commits
        val dirty = dirtyRequested && StatusService(repository).compute().changed.isNotEmpty()
        for (targetSpec in targets) {
            val target = parser.resolveCommit(targetSpec)
            val targetAncestors = if (firstParent) {
                firstParentChain(target).toSet()
            } else {
                ancestors(target)
            }
            val best = filtered.mapNotNull { candidate ->
                val distance = if (firstParent) {
                    val chain = firstParentChain(target)
                    val position = chain.indexOf(candidate.commit)
                    if (position < 0) null else position
                } else {
                    if (candidate.commit !in targetAncestors) {
                        null
                    } else {
                        val tagAncestors = ancestors(candidate.commit)
                        targetAncestors.count { it !in tagAncestors }
                    }
                }
                if (distance == null) null else candidate to distance
            }.minWithOrNull(
                compareBy<Pair<Candidate, Int>> { it.second }
                    .thenByDescending { it.first.taggerDate }
                    .thenBy { it.first.shortName }
            )
            if (best == null) {
                if (always) {
                    out.line(abbreviate(repository, target, abbrev))
                    continue
                }
                if (exactMatch) {
                    throw CliFailure("no tag exactly matches '${target.name()}'")
                }
                if (!includeTags && hasLightweightTag) {
                    throw CliFailure(
                        "No annotated tags can describe '${target.name()}'.\n" +
                            "However, there were unannotated tags: try --tags."
                    )
                }
                throw CliFailure(
                    "No names found, cannot describe anything."
                )
            }
            val (candidate, distance) = best
            if (exactMatch && distance != 0) {
                throw CliFailure("no tag exactly matches '${target.name()}'")
            }
            val described = if (distance == 0 && !long) {
                candidate.shortName
            } else {
                "${candidate.shortName}-$distance-g" +
                    abbreviate(repository, target, abbrev)
            }
            out.line(described + if (dirty) dirtyMark else "")
        }
        return 0
    }

    private fun commandClean(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var dryRun = false
        var forceCount = 0
        var directories = false
        var includeIgnored = false
        var ignoredOnly = false
        var quiet = false
        val excludes = mutableListOf<String>()
        val pathspecs = mutableListOf<String>()
        var afterTerminator = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                pathspecs.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--dry-run" -> dryRun = true
                argument == "--force" -> forceCount++
                argument == "--quiet" -> quiet = true
                argument == "-d" -> directories = true
                argument == "-x" -> includeIgnored = true
                argument == "-X" -> ignoredOnly = true
                argument == "--exclude" -> {
                    excludes.add(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--exclude=") ->
                    excludes.add(argument.substringAfter('='))
                argument == "-e" -> {
                    excludes.add(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("-e") && argument.length > 2 ->
                    excludes.add(argument.substring(2))
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("clean")
                argument.startsWith("--") -> unknownOption("clean", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.drop(1)) {
                        when (flag) {
                            'n' -> dryRun = true
                            'f' -> forceCount++
                            'd' -> directories = true
                            'x' -> includeIgnored = true
                            'X' -> ignoredOnly = true
                            'q' -> quiet = true
                            else -> unknownOption("clean", "-$flag")
                        }
                    }
                }
                else -> pathspecs.add(argument)
            }
            index++
        }
        if (includeIgnored && ignoredOnly) {
            throw CliFailure("options '-x' and '-X' cannot be used together")
        }
        val repository = openWorkTreeRepository(host, workDir, gitDirOption)
        val requireForce = repository.config.getBoolean("clean", null, "requireForce") ?: true
        if (!dryRun && forceCount == 0 && requireForce) {
            err.line("fatal: clean.requireForce is true and -f not given: refusing to clean")
            return 128
        }
        val prefix = invocationPrefix(host, workDir, repository)
        val defaultPathspec = pathspecs.isEmpty()
        val resolvedSpecs = resolvePathspecs(
            if (defaultPathspec) listOf(".") else pathspecs,
            prefix
        )
        val result = CleanService(repository).execute(
            CleanOptions(
                dryRun = dryRun,
                forceCount = forceCount,
                directories = directories,
                includeIgnored = includeIgnored,
                ignoredOnly = ignoredOnly,
                quiet = quiet,
                excludes = excludes,
                pathspecs = resolvedSpecs,
                defaultPathspec = defaultPathspec,
                protectedDirectory = prefix.ifEmpty { null }
            )
        )
        if (!quiet && dryRun && result.refusedCurrentDirectory) {
            out.line("Would refuse to remove current working directory")
        }
        for (candidate in result.candidates) {
            if (quiet) continue
            val display = cleanDisplayPath(prefix, candidate.path, candidate.directory)
            out.line((if (dryRun) "Would remove " else "Removing ") + display)
        }
        for (warning in result.warnings) err.line(warning)
        return 0
    }

    private fun cleanDisplayPath(
        prefix: String,
        path: String,
        directory: Boolean
    ): String {
        if (prefix.isEmpty()) return path + if (directory) "/" else ""
        val prefixParts = prefix.split('/').filter { it.isNotEmpty() }
        val pathParts = path.split('/').filter { it.isNotEmpty() }
        var common = 0
        while (common < prefixParts.size && common < pathParts.size &&
            prefixParts[common] == pathParts[common]
        ) {
            common++
        }
        val up = List(prefixParts.size - common) { ".." }
        val down = pathParts.drop(common)
        val relative = (up + down).joinToString("/")
        // Git prints paths inside the invocation directory as `./name`
        // without a directory slash, while sibling paths keep the slash.
        val suffix = if (directory && relative.startsWith("..")) "/" else ""
        return if (relative.startsWith("..")) relative + suffix else "./$relative"
    }

    private fun commandForEachRef(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var format: String? = null
        var count: Int? = null
        var shell = false
        var omitEmpty = false
        var mergedFilter: String? = null
        var noMergedFilter: String? = null
        var containsFilter: String? = null
        var noContainsFilter: String? = null
        var pointsAtFilter: String? = null
        val sortSpecs = mutableListOf<String>()
        val patterns = mutableListOf<String>()
        var afterTerminator = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                patterns.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--format" -> {
                    format = requiredOptionValue(args, index, argument)
                    index++
                }
                argument.startsWith("--format=") ->
                    format = argument.substringAfter('=')
                argument == "--count" -> {
                    val raw = requiredOptionValue(args, index, argument)
                    val parsed = raw.toIntOrNull()
                    if (parsed == null || parsed < 0) {
                        throw CliFailure(
                            "invalid --count argument: `$raw'\n${commandUsage("for-each-ref")}",
                            exitCode = 129,
                            prefix = "error"
                        )
                    }
                    count = parsed
                    index++
                }
                argument.startsWith("--count=") -> {
                    val raw = argument.substringAfter('=')
                    val parsed = raw.toIntOrNull()
                    if (parsed == null || parsed < 0) {
                        throw CliFailure(
                            "invalid --count argument: `$raw'\n${commandUsage("for-each-ref")}",
                            exitCode = 129,
                            prefix = "error"
                        )
                    }
                    count = parsed
                }
                argument == "--sort" -> {
                    sortSpecs.add(requiredOptionValue(args, index, argument))
                    index++
                }
                argument.startsWith("--sort=") ->
                    sortSpecs.add(argument.substringAfter('='))
                argument == "--shell" -> shell = true
                argument == "--omit-empty" -> omitEmpty = true
                argument == "--merged" -> {
                    val next = args.getOrNull(index + 1)
                    if (next != null) {
                        mergedFilter = next
                        index++
                    } else {
                        mergedFilter = "HEAD"
                    }
                }
                argument.startsWith("--merged=") ->
                    mergedFilter = argument.substringAfter('=')
                argument == "--no-merged" -> {
                    val next = args.getOrNull(index + 1)
                    if (next != null) {
                        noMergedFilter = next
                        index++
                    } else {
                        noMergedFilter = "HEAD"
                    }
                }
                argument.startsWith("--no-merged=") ->
                    noMergedFilter = argument.substringAfter('=')
                argument == "--contains" -> {
                    val next = args.getOrNull(index + 1)
                    if (next != null) {
                        containsFilter = next
                        index++
                    } else {
                        containsFilter = "HEAD"
                    }
                }
                argument.startsWith("--contains=") ->
                    containsFilter = argument.substringAfter('=')
                argument == "--no-contains" -> {
                    val next = args.getOrNull(index + 1)
                    if (next != null) {
                        noContainsFilter = next
                        index++
                    } else {
                        noContainsFilter = "HEAD"
                    }
                }
                argument.startsWith("--no-contains=") ->
                    noContainsFilter = argument.substringAfter('=')
                argument == "--points-at" -> {
                    pointsAtFilter = args.getOrNull(index + 1) ?: throw CliFailure(
                        "option `points-at' requires a value",
                        exitCode = 129,
                        prefix = "error"
                    )
                    index++
                }
                argument.startsWith("--points-at=") ->
                    pointsAtFilter = argument.substringAfter('=')
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("for-each-ref")
                argument.startsWith("-") -> unknownOption("for-each-ref", argument)
                else -> patterns.add(argument)
            }
            index++
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val database = repository.refDatabase
        val compiledPatterns = patterns
        val headTarget = (database.get("HEAD") as? SymbolicRef)
            ?.let { dereference(database, it.target) }

        data class View(
            val name: String,
            val id: ObjectId,
            val raw: RawObject,
            val symref: String?,
            val index: Int
        )

        fun peelToCommit(id: ObjectId): ObjectId? {
            var current = id
            repeat(16) {
                if (!repository.objectDatabase.has(current)) return null
                val raw = repository.objectDatabase.readRaw(current)
                when (raw.type) {
                    ObjectType.COMMIT -> return current
                    ObjectType.TAG -> current = Tag.parse(raw.data).objectId
                    else -> return null
                }
            }
            return null
        }

        fun resolveFilter(
            value: String,
            label: String,
            exitCode: Int = 128,
            prefix: String = "fatal"
        ): ObjectId = try {
            RevisionParser(repository).resolve(value)
        } catch (_: Exception) {
            throw CliFailure(
                "malformed object name $label",
                exitCode = exitCode,
                prefix = prefix
            )
        }

        val mergedTarget = mergedFilter?.let {
            peelToCommit(resolveFilter(it, it))
                ?: throw CliFailure("malformed object name $it", exitCode = 128)
        }
        val noMergedTarget = noMergedFilter?.let {
            peelToCommit(resolveFilter(it, it))
                ?: throw CliFailure("malformed object name $it", exitCode = 128)
        }
        val containsTarget = containsFilter?.let {
            peelToCommit(
                resolveFilter(it, it, exitCode = 129, prefix = "error")
            ) ?: throw CliFailure(
                "malformed object name $it",
                exitCode = 129,
                prefix = "error"
            )
        }
        val noContainsTarget = noContainsFilter?.let {
            peelToCommit(
                resolveFilter(it, it, exitCode = 129, prefix = "error")
            ) ?: throw CliFailure(
                "malformed object name $it",
                exitCode = 129,
                prefix = "error"
            )
        }
        val pointsAtTarget = pointsAtFilter?.let {
            resolveFilter(it, "'$it'", exitCode = 129, prefix = "error")
        }

        val views = database.list("refs/")
            .filter { ref ->
                compiledPatterns.isEmpty() ||
                    compiledPatterns.any { WildMatch.matches(it, ref.name, pathname = true) }
            }
            .mapNotNull { ref ->
                val id = database.resolve(ref.name) ?: return@mapNotNull null
                if (!repository.objectDatabase.has(id)) return@mapNotNull null
                val raw = repository.objectDatabase.readRaw(id)
                val tip = peelToCommit(id)
                if (mergedTarget != null &&
                    (tip == null || !MergeBase.isAncestor(repository, tip, mergedTarget))
                ) {
                    return@mapNotNull null
                }
                if (noMergedTarget != null &&
                    (tip == null || MergeBase.isAncestor(repository, tip, noMergedTarget))
                ) {
                    return@mapNotNull null
                }
                if (containsTarget != null &&
                    (tip == null || !MergeBase.isAncestor(repository, containsTarget, tip))
                ) {
                    return@mapNotNull null
                }
                if (noContainsTarget != null &&
                    tip != null && MergeBase.isAncestor(repository, noContainsTarget, tip)
                ) {
                    return@mapNotNull null
                }
                if (pointsAtTarget != null &&
                    id != pointsAtTarget && tip != pointsAtTarget
                ) {
                    return@mapNotNull null
                }
                View(
                    name = ref.name,
                    id = id,
                    raw = raw,
                    symref = (ref as? SymbolicRef)?.target,
                    index = 0
                )
            }
            .mapIndexed { position, view -> view.copy(index = position) }

        fun commit(view: View): Commit? =
            if (view.raw.type == ObjectType.COMMIT) Commit.parse(view.raw.data) else null

        fun tag(view: View): Tag? =
            if (view.raw.type == ObjectType.TAG) Tag.parse(view.raw.data) else null

        fun message(view: View): ByteArray = when (view.raw.type) {
            ObjectType.COMMIT -> Commit.parse(view.raw.data).messageBytes
            ObjectType.TAG -> Tag.parse(view.raw.data).messageBytes
            else -> ByteArray(0)
        }

        fun dateIdent(view: View, atom: String): PersonIdent? {
            val commit = commit(view)
            val tag = tag(view)
            return when (atom) {
                "authordate" -> commit?.author
                "committerdate" -> commit?.committer
                "taggerdate" -> tag?.tagger
                "creatordate" -> tag?.tagger ?: commit?.committer
                else -> null
            }
        }

        fun dateValue(view: View, atom: String, modifier: String = ""): String {
            val ident = dateIdent(view, atom) ?: return ""
            if (modifier == "unix") return ident.whenSeconds.toString()
            return GitDate.formatDefault(ident.whenSeconds, ident.tzOffsetMinutes)
        }

        fun atomValue(view: View, atomExpression: String): String {
            val base = atomExpression.substringBefore(':')
            val modifier = atomExpression.substringAfter(':', "")
            return when (base) {
                "refname" -> if (modifier == "short") {
                    val short = shortenRef(view.name)
                    if (view.name.startsWith("refs/remotes/") && short.endsWith("/HEAD")) {
                        short.removeSuffix("/HEAD")
                    } else {
                        short
                    }
                } else {
                    view.name
                }
                "objectname" -> if (modifier == "short") {
                    abbreviate(repository, view.id, 7)
                } else {
                    view.id.name()
                }
                "objecttype" -> view.raw.type.label
                "objectsize" -> view.raw.data.size.toString()
                "subject" -> displaySubject(
                    message(view).decodeToString(),
                    trimTrailingWhitespace = false
                )
                "body" -> {
                    val text = message(view).decodeToString()
                    val separator = text.indexOf("\n\n")
                    if (separator >= 0) text.substring(separator + 2) else ""
                }
                "contents" -> message(view).decodeToString()
                "authorname" -> commit(view)?.author?.name.orEmpty()
                "authoremail" -> commit(view)?.author?.let { "<${it.email}>" }.orEmpty()
                "authordate" -> dateValue(view, "authordate", modifier)
                "committername" -> commit(view)?.committer?.name.orEmpty()
                "committeremail" ->
                    commit(view)?.committer?.let { "<${it.email}>" }.orEmpty()
                "committerdate" -> dateValue(view, "committerdate", modifier)
                "taggername" -> tag(view)?.tagger?.name.orEmpty()
                "taggeremail" -> tag(view)?.tagger?.let { "<${it.email}>" }.orEmpty()
                "taggerdate" -> dateValue(view, "taggerdate", modifier)
                "creatordate" -> dateValue(view, "creatordate", modifier)
                "creator" -> {
                    val ident = tag(view)?.tagger ?: commit(view)?.committer
                    if (ident == null) {
                        ""
                    } else {
                        "${ident.name} <${ident.email}> ${ident.whenSeconds} " +
                            GitDate.formatOffset(ident.tzOffsetMinutes)
                    }
                }
                "HEAD" -> if (view.name == headTarget) "*" else " "
                "symref" -> view.symref.orEmpty()
                else -> throw CliFailure("unknown field name: $atomExpression")
            }
        }

        fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
        fun render(view: View, template: String): String = buildString {
            var position = 0
            while (position < template.length) {
                val character = template[position]
                if (character != '%' || position + 1 >= template.length) {
                    append(character)
                    position++
                    continue
                }
                if (template[position + 1] == '%') {
                    append('%')
                    position += 2
                    continue
                }
                if (template[position + 1] != '(') {
                    append('%')
                    position++
                    continue
                }
                val close = template.indexOf(')', position + 2)
                if (close < 0) {
                    throw CliFailure("malformed format string: $template")
                }
                val atom = template.substring(position + 2, close)
                val value = atomValue(view, atom)
                if (shell) append(quote(value)) else append(value)
                position = close + 1
            }
        }

        val effectiveFormat = format ?: "%(objectname) %(objecttype)\t%(refname)"
        val keys = if (sortSpecs.isEmpty()) listOf("refname") else sortSpecs
        val comparators = keys.map { key ->
            val descending = key.startsWith("-")
            val atom = key.removePrefix("-")
            val base: Comparator<View> = when (atom) {
                "refname" -> compareBy { it.name }
                "objectname" -> compareBy { it.id.name() }
                "objecttype" -> compareBy { it.raw.type.label }
                "objectsize" -> compareBy { it.raw.data.size.toLong() }
                "authordate" -> compareBy { dateIdent(it, "authordate")?.whenSeconds ?: 0L }
                "committerdate" -> compareBy {
                    dateIdent(it, "committerdate")?.whenSeconds ?: 0L
                }
                "taggerdate" -> compareBy { dateIdent(it, "taggerdate")?.whenSeconds ?: 0L }
                "creatordate" -> compareBy { dateIdent(it, "creatordate")?.whenSeconds ?: 0L }
                else -> throw CliFailure("unknown field name: $atom")
            }
            if (descending) base.reversed() else base
        }
        // Git makes the last --sort key the primary key and earlier keys
        // tie-breakers, then preserves ref order for equal entries.
        val comparator = comparators.reduceOrNull { left, right -> right.then(left) }
            ?.thenBy { it.index }
            ?: compareBy { it.index }
        val selected = views.sortedWith(comparator).let { sorted ->
            if (count == null) sorted else sorted.take(count!!)
        }

        var emitted = 0
        for (view in selected) {
            val rendered = render(view, effectiveFormat)
            if (omitEmpty && rendered.isEmpty()) continue
            out.line(rendered)
            emitted++
        }
        return 0
    }

    private fun commandRemote(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var verbose = false
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            when {
                argument == "-v" || argument == "--verbose" -> {
                    verbose = true
                    index++
                }
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("remote")
                argument == "--" -> {
                    index++
                    break
                }
                argument.startsWith("-") -> unknownOption("remote", argument)
                else -> break
            }
        }
        val positional = args.drop(index)
        val repository = openRepository(host, workDir, gitDirOption)
        val database = repository.refDatabase
        val config = repository.config

        fun requireRemoteName(name: String) {
            if (!database.isValidRefName("refs/remotes/$name/HEAD")) {
                throw CliFailure("'$name' is not a valid remote name")
            }
        }

        fun exists(name: String): Boolean = config.subsections("remote").contains(name)

        fun list() {
            for (name in config.subsections("remote").sorted()) {
                if (!verbose) {
                    out.line(name)
                    continue
                }
                val url = config.getString("remote", name, "url").orEmpty()
                out.line("$name\t$url (fetch)")
                val push = config.getString("remote", name, "pushurl") ?: url
                out.line("$name\t$push (push)")
            }
        }

        fun matchesLongOption(argument: String, name: String): Boolean {
            if (!argument.startsWith("--") || argument == "--") return false
            val body = argument.removePrefix("--")
            return body.isNotEmpty() && name.removePrefix("--").startsWith(body)
        }

        fun combinedShortOptions(argument: String): String? =
            if (argument.length > 2 && argument.startsWith("-") &&
                !argument.startsWith("--")
            ) {
                argument.removePrefix("-")
            } else {
                null
            }

        fun isFullObjectId(value: String): Boolean =
            value.length == ObjectId.HEX_CHARS && value.all { character ->
                character in '0'..'9' || character.lowercaseChar() in 'a'..'f'
            }

        fun validRefspec(raw: String): Boolean {
            if (raw.startsWith("^")) {
                val pattern = raw.removePrefix("^")
                return pattern.isNotEmpty() && ':' !in pattern &&
                    !isFullObjectId(pattern) &&
                    database.isValidRefSpecPattern(pattern)
            }
            val body = raw.removePrefix("+")
            val colon = body.indexOf(':')
            val sourcePattern = if (colon < 0) body else body.substring(0, colon)
            val destinationPattern = if (colon < 0) {
                null
            } else {
                body.substring(colon + 1)
            }
            if (sourcePattern.isNotEmpty() &&
                !database.isValidRefSpecPattern(sourcePattern)
            ) {
                return false
            }
            if (destinationPattern == null) {
                if ('*' in sourcePattern) return false
            } else {
                if (destinationPattern.isEmpty()) {
                    if ('*' in sourcePattern) return false
                } else {
                    if (!database.isValidRefSpecPattern(destinationPattern)) return false
                    if (sourcePattern.count { it == '*' } !=
                        destinationPattern.count { it == '*' }
                    ) {
                        return false
                    }
                }
            }
            return true
        }

        fun invalidRemoteRefspec(): String? {
            for (remoteName in config.subsections("remote").sorted()) {
                for (spec in config.getAll("remote", remoteName, "fetch")) {
                    if (!validRefspec(spec)) return spec
                }
            }
            return null
        }

        fun reportInvalidRemoteRefspec(): Int? {
            val spec = invalidRemoteRefspec() ?: return null
            err.line("fatal: invalid refspec '$spec'")
            return 128
        }

        val command = positional.firstOrNull()
        when (command) {
            null -> {
                list()
                return 0
            }
            "add" -> {
                if (positional.size != 3) return usageFailure("remote", exitCode = 129)
                val name = positional[1]
                val url = positional[2]
                requireRemoteName(name)
                if (exists(name)) {
                    err.line("error: remote $name already exists.")
                    return 3
                }
                config.setString("remote", name, "url", url)
                config.setString(
                    "remote",
                    name,
                    "fetch",
                    "+refs/heads/*:refs/remotes/$name/*"
                )
                repository.saveConfig()
                return 0
            }
            "remove", "rm" -> {
                if (positional.size != 2) return usageFailure("remote", exitCode = 129)
                val name = positional[1]
                if (!exists(name)) {
                    err.line("error: No such remote: '$name'")
                    return 2
                }
                config.removeSection("remote", name)
                for (branch in config.subsections("branch")) {
                    if (config.getString("branch", branch, "remote") != name) continue
                    config.remove("branch", branch, "remote")
                    config.remove("branch", branch, "merge")
                }
                repository.saveConfig()
                for (ref in database.list("refs/remotes/$name/")) {
                    database.delete(ref.name)
                }
                if (database.get("refs/remotes/$name/HEAD") != null) {
                    database.delete("refs/remotes/$name/HEAD")
                }
                return 0
            }
            "rename" -> {
                if (positional.size != 3) return usageFailure("remote", exitCode = 129)
                val old = positional[1]
                val new = positional[2]
                if (!exists(old)) {
                    err.line("error: No such remote: '$old'")
                    return 2
                }
                requireRemoteName(new)
                if (exists(new)) {
                    err.line("error: remote $new already exists.")
                    return 3
                }
                config.renameSection("remote", old, "remote", new)
                for (key in listOf("fetch", "push")) {
                    val values = config.getAll("remote", new, key)
                    if (values.isEmpty()) continue
                    config.remove("remote", new, key)
                    values.forEachIndexed { valueIndex, value ->
                        val rewritten = value.replace(
                            "refs/remotes/$old/",
                            "refs/remotes/$new/"
                        )
                        if (valueIndex == 0) {
                            config.setString("remote", new, key, rewritten)
                        } else {
                            config.addString("remote", new, key, rewritten)
                        }
                    }
                }
                for (branch in config.subsections("branch")) {
                    if (config.getString("branch", branch, "remote") == old) {
                        config.setString("branch", branch, "remote", new)
                    }
                }
                repository.saveConfig()

                val prefix = "refs/remotes/$old/"
                for (ref in database.list(prefix)) {
                    val suffix = ref.name.removePrefix(prefix)
                    val target = "refs/remotes/$new/$suffix"
                    when (ref) {
                        is SymbolicRef -> {
                            val rewritten = ref.target.replace(
                                "refs/remotes/$old/",
                                "refs/remotes/$new/"
                            )
                            database.link(target, rewritten)
                        }
                        is DirectRef -> database.update(target, ref.objectId, ObjectId.ZERO)
                    }
                    database.delete(ref.name)
                }
                return 0
            }
            "prune" -> {
                var dryRun = false
                val names = mutableListOf<String>()
                var afterTerminator = false
                for (argument in positional.drop(1)) {
                    if (afterTerminator) {
                        if (argument.startsWith("-")) {
                            err.line("fatal: strange pathname '$argument' blocked")
                            return 128
                        }
                        names.add(argument)
                        continue
                    }
                    when {
                        argument == "--" -> afterTerminator = true
                        argument == "-n" || matchesLongOption(argument, "dry-run") ->
                            dryRun = true
                        argument == "--no-dry-run" -> dryRun = false
                        argument == "-h" || matchesLongOption(argument, "help") ->
                            throw HelpRequested("remote")
                        argument.startsWith("-") && argument != "-" -> {
                            val combined = combinedShortOptions(argument)
                            if (combined == null || combined.any { it != 'n' }) {
                                unknownOption("remote prune", argument)
                            }
                            dryRun = true
                        }
                        else -> names.add(argument)
                    }
                }
                if (names.isEmpty()) return usageFailure("remote", exitCode = 129)
                val strangeName = names.firstOrNull { it.startsWith("-") }
                if (strangeName != null) {
                    err.line("fatal: strange pathname '$strangeName' blocked")
                    return 128
                }
                reportInvalidRemoteRefspec()?.let { return it }

                fun openRemoteOrReport(url: String): Repository? {
                    val filePath = localPathFromFileUrl(host, url, workDir)
                    val sourcePath = filePath
                        ?: if (url.startsWith("/")) url else host.resolvePath(workDir, url)
                    return try {
                        host.openRepositoryAt(sourcePath)
                    } catch (_: Exception) {
                        err.line("fatal: '$url' does not appear to be a git repository")
                        err.line("fatal: Could not read from remote repository.")
                        err.line("")
                        err.line("Please make sure you have the correct access rights")
                        err.line("and the repository exists.")
                        null
                    }
                }

                fun refPatternMatches(pattern: String, name: String): Boolean {
                    if ('*' !in pattern) return pattern == name
                    val prefix = pattern.substringBefore('*')
                    val suffix = pattern.substringAfter('*')
                    return name.length >= prefix.length + suffix.length &&
                        name.startsWith(prefix) && name.endsWith(suffix)
                }

                fun configuredMappings(
                    name: String
                ): Triple<List<Pair<String, String>>, List<String>, String?> {
                    val allSpecs = config.getAll("remote", name, "fetch")
                    val excluded = ArrayList<String>()
                    val mappings = ArrayList<Pair<String, String>>()
                    for (raw in allSpecs) {
                        if (!validRefspec(raw)) return Triple(mappings, excluded, raw)
                        if (raw.startsWith("^")) {
                            excluded.add(raw.removePrefix("^"))
                            continue
                        }
                        val body = raw.removePrefix("+")
                        val colon = body.indexOf(':')
                        if (colon < 0) continue
                        val sourcePattern = body.substring(0, colon)
                        val destinationPattern = body.substring(colon + 1)
                        // Git's prune only tracks full destination ref names;
                        // shorthand destinations are expanded for fetch but not
                        // considered when deciding which refs are stale.
                        if (destinationPattern.isNotEmpty() &&
                            destinationPattern.startsWith("refs/")
                        ) {
                            mappings.add(sourcePattern to destinationPattern)
                        }
                    }
                    return Triple(mappings, excluded, null)
                }

                fun mappedSource(
                    candidate: String,
                    sourcePattern: String,
                    destinationPattern: String
                ): String? {
                    if ('*' !in destinationPattern) {
                        return if (candidate == destinationPattern) sourcePattern else null
                    }
                    val prefix = destinationPattern.substringBefore('*')
                    val suffix = destinationPattern.substringAfter('*')
                    if (candidate.length < prefix.length + suffix.length) return null
                    if (!candidate.startsWith(prefix) || !candidate.endsWith(suffix)) {
                        return null
                    }
                    val middle = candidate.substring(
                        prefix.length,
                        candidate.length - suffix.length
                    )
                    return sourcePattern.replace("*", middle)
                }

                fun staleRefs(
                    name: String,
                    source: Repository,
                    mappings: List<Pair<String, String>>,
                    excluded: List<String>
                ): List<String> {
                    val candidates = mutableSetOf<String>()
                    for ((_, destinationPattern) in mappings) {
                        if ('*' in destinationPattern) {
                            val prefix = destinationPattern.substringBefore('*')
                            val suffix = destinationPattern.substringAfter('*')
                            for (ref in database.list(prefix)) {
                                if (ref is SymbolicRef) continue
                                if (ref.name.length < prefix.length + suffix.length) continue
                                if (!ref.name.startsWith(prefix)) continue
                                if (!ref.name.endsWith(suffix)) continue
                                candidates.add(ref.name)
                            }
                        } else {
                            val ref = database.get(destinationPattern)
                            if (ref != null && ref !is SymbolicRef) {
                                candidates.add(destinationPattern)
                            }
                        }
                    }

                    val stale = mutableSetOf<String>()
                    for (candidate in candidates) {
                        var matched = false
                        var live = false
                        var missingIncluded = false
                        for ((sourcePattern, destinationPattern) in mappings) {
                            val sourceName = mappedSource(
                                candidate,
                                sourcePattern,
                                destinationPattern
                            ) ?: continue
                            matched = true
                            if (excluded.any { refPatternMatches(it, sourceName) }) {
                                continue
                            }
                            if (isFullObjectId(sourcePattern)) {
                                // A refspec pinned to an object id always has
                                // a source, even when the object is absent.
                                live = true
                            } else if (sourceName.isNotEmpty() &&
                                source.refDatabase.resolve(sourceName) != null
                            ) {
                                live = true
                            } else {
                                missingIncluded = true
                            }
                        }
                        if (matched && !live && missingIncluded) stale.add(candidate)
                    }
                    return stale.sorted()
                }

                fun danglingSymrefs(targets: Set<String>): List<Pair<String, String>> {
                    val symrefs = database.list("refs/").filterIsInstance<SymbolicRef>()
                    val roots = targets.associateWith { it }.toMutableMap()
                    var changed = true
                    while (changed) {
                        changed = false
                        for (ref in symrefs) {
                            val root = roots[ref.target] ?: continue
                            if (ref.name !in roots) {
                                roots[ref.name] = root
                                changed = true
                            }
                        }
                    }
                    return roots
                        .filterKeys { it !in targets }
                        .map { it.key to it.value }
                        .sortedBy { it.first }
                }

                for (name in names) {
                    val (mappings, excluded, invalidSpec) = configuredMappings(name)
                    if (invalidSpec != null) {
                        err.line("fatal: invalid refspec '$invalidSpec'")
                        return 128
                    }
                    val url = config.getAll("remote", name, "url").firstOrNull() ?: name
                    val source = openRemoteOrReport(url) ?: return 128
                    val stale = staleRefs(name, source, mappings, excluded)
                    if (stale.isEmpty()) continue
                    out.line("Pruning $name")
                    out.line("URL: $url")
                    for (ref in stale) {
                        val displayed = ref.removePrefix("refs/remotes/")
                        out.line(" * [${if (dryRun) "would prune" else "pruned"}] $displayed")
                    }
                    if (!dryRun) database.deleteAll(stale)
                    for ((symref, target) in danglingSymrefs(stale.toSet())) {
                        out.line(
                            if (dryRun) {
                                " $symref will become dangling after $target is deleted"
                            } else {
                                " $symref has become dangling after $target was deleted"
                            }
                        )
                    }
                }
                return 0
            }
            "set-head" -> {
                var auto = false
                var delete = false
                val values = mutableListOf<String>()
                var afterTerminator = false
                for (argument in positional.drop(1)) {
                    if (afterTerminator) {
                        values.add(argument)
                        continue
                    }
                    when {
                        argument == "--" -> afterTerminator = true
                        argument == "-a" || matchesLongOption(argument, "auto") ->
                            auto = true
                        argument == "--no-auto" -> auto = false
                        argument == "-d" || matchesLongOption(argument, "delete") ->
                            delete = true
                        argument == "--no-delete" -> delete = false
                        argument == "-h" || matchesLongOption(argument, "help") ->
                            throw HelpRequested("remote")
                        argument.startsWith("-") -> {
                            val combined = combinedShortOptions(argument)
                            if (combined == null || combined.any { it != 'a' && it != 'd' }) {
                                unknownOption("remote set-head", argument)
                            }
                            if ('a' in combined) auto = true
                            if ('d' in combined) delete = true
                        }
                        else -> values.add(argument)
                    }
                }
                val name = values.firstOrNull()
                val branch = values.getOrNull(1)
                if (name == null || values.size > 2 || (auto && delete) ||
                    (auto && branch != null) || (delete && branch != null) ||
                    (!auto && !delete && branch == null)
                ) {
                    return usageFailure("remote", exitCode = 129)
                }
                reportInvalidRemoteRefspec()?.let { return it }
                val trackingHead = "refs/remotes/$name/HEAD"

                fun trackingHeadLogIsDirectory(): Boolean {
                    val path = "logs/$trackingHead"
                    if (!repository.gitDir.isDirectory(path)) return false
                    if (!ReflogWriter(repository.gitDir, repository.config)
                            .shouldLog(trackingHead)
                    ) {
                        return false
                    }
                    if (repository.gitDir.list(path).isEmpty()) {
                        repository.gitDir.delete(path)
                        return false
                    }
                    return true
                }

                fun reportTrackingHeadLogDirectory(): Int {
                    err.line(
                        "error: cannot update the ref '$trackingHead': there are " +
                            "still logs under '.git/logs/$trackingHead'"
                    )
                    err.line("error: Could not set up $trackingHead")
                    return 1
                }

                fun writeSetHeadReflog(oldId: ObjectId, newId: ObjectId) {
                    val writer = ReflogWriter(repository.gitDir, repository.config)
                    val ident = reflogIdentity(host, repository)
                    try {
                        writer.append(trackingHead, oldId, newId, ident, "remote set-head")
                    } catch (exception: RefUpdateException) {
                        val lock = "logs/$trackingHead.lock"
                        if (!repository.gitDir.isFile(lock)) throw exception
                        // Git's ref-transaction path appends the reflog without
                        // taking this lock and leaves an existing lock in place.
                        val path = "logs/$trackingHead"
                        val previous = if (repository.gitDir.isFile(path)) {
                            repository.gitDir.read(path)
                        } else {
                            ByteArray(0)
                        }
                        val line = "${oldId.name()} ${newId.name()} " +
                            "${ident.toGitString()}\tremote set-head\n"
                        repository.gitDir.write(path, previous + line.encodeToByteArray())
                    }
                }

                if (!delete && trackingHeadLogIsDirectory()) {
                    return reportTrackingHeadLogDirectory()
                }
                if (repository.gitDir.isFile("$trackingHead.lock")) {
                    err.line(
                        "error: cannot lock ref '$trackingHead': " +
                            "lock file already exists"
                    )
                    err.line("error: Could not set up $trackingHead")
                    return 1
                }
                if (auto) {
                    val url = config.getAll("remote", name, "url").firstOrNull() ?: name
                    val filePath = localPathFromFileUrl(host, url, workDir)
                    val sourcePath = filePath
                        ?: if (url.startsWith("/")) url else host.resolvePath(workDir, url)
                    val source = try {
                        host.openRepositoryAt(sourcePath)
                    } catch (_: Exception) {
                        err.line("fatal: '$url' does not appear to be a git repository")
                        err.line("fatal: Could not read from remote repository.")
                        err.line("")
                        err.line("Please make sure you have the correct access rights")
                        err.line("and the repository exists.")
                        return 128
                    }
                    val head = source.refDatabase.head()
                    val defaultBranch = when (head) {
                        is SymbolicRef -> {
                            var target = head.target
                            var depth = 0
                            while (depth < 16) {
                                val targetRef = source.refDatabase.get(target)
                                if (targetRef !is SymbolicRef) break
                                target = targetRef.target
                                depth++
                            }
                            if (source.refDatabase.resolve(target) == null) {
                                err.line("error: Cannot determine remote HEAD")
                                return 1
                            }
                            target.removePrefix("refs/heads/")
                        }
                        is DirectRef -> {
                            val matches = source.refDatabase.list("refs/heads/")
                                .filter { it !is SymbolicRef }
                                .filter {
                                    source.refDatabase.resolve(it.name) == head.objectId
                                }
                                .map { it.name.removePrefix("refs/heads/") }
                                .sorted()
                            when {
                                matches.isEmpty() -> {
                                    err.line("error: Cannot determine remote HEAD")
                                    return 1
                                }
                                matches.size > 1 -> {
                                    err.line(
                                        "error: Multiple remote HEAD branches. " +
                                            "Please choose one explicitly with:"
                                    )
                                    for (match in matches) {
                                        err.line("  kgit remote set-head $name $match")
                                    }
                                    return 1
                                }
                                else -> matches[0]
                            }
                        }
                        else -> {
                            err.line("error: Cannot determine remote HEAD")
                            return 1
                        }
                    }
                    val tracking = "refs/remotes/$name/$defaultBranch"
                    val trackingId = database.resolve(tracking)
                    if (trackingId == null) {
                        err.line("error: Not a valid ref: $tracking")
                        return 1
                    }
                    val existing = database.get(trackingHead)
                    when {
                        existing is SymbolicRef && existing.target == tracking -> {
                            writeSetHeadReflog(trackingId, trackingId)
                            out.line(
                                "'$name/HEAD' is unchanged and points to " +
                                    "'$defaultBranch'"
                            )
                        }
                        existing == null -> {
                            database.link(trackingHead, tracking)
                            writeSetHeadReflog(ObjectId.ZERO, trackingId)
                            out.line(
                                "'$name/HEAD' is now created and points to " +
                                    "'$defaultBranch'"
                            )
                        }
                        else -> {
                            val customTarget = (existing as? SymbolicRef)
                                ?.target
                                ?.takeIf { !it.startsWith("refs/remotes/$name/") }
                            val previous = when (existing) {
                                is SymbolicRef -> existing.target.removePrefix(
                                    "refs/remotes/$name/"
                                )
                                is DirectRef -> {
                                    if (database.resolve(tracking) == existing.objectId) {
                                        database.link(trackingHead, tracking)
                                        writeSetHeadReflog(existing.objectId, trackingId)
                                        out.line(
                                            "'$name/HEAD' is unchanged and points to " +
                                                "'$defaultBranch'"
                                        )
                                        return 0
                                    }
                                    existing.objectId.name().take(7)
                                }
                            }
                            val oldId = when (existing) {
                                is DirectRef -> existing.objectId
                                is SymbolicRef ->
                                    database.resolve(existing.name) ?: ObjectId.ZERO
                            }
                            database.link(trackingHead, tracking)
                            writeSetHeadReflog(oldId, trackingId)
                            if (customTarget != null) {
                                out.line(
                                    "'$name/HEAD' used to point to '$customTarget' " +
                                        "(which is not a remote branch), but now points " +
                                        "to '$defaultBranch'"
                                )
                            } else {
                                out.line(
                                    "'$name/HEAD' has changed from '$previous' and now " +
                                        "points to '$defaultBranch'"
                                )
                            }
                        }
                    }
                    return 0
                }
                if (delete) {
                    if (database.isValidRefName(trackingHead)) {
                        database.delete(trackingHead)
                    }
                    return 0
                }
                val tracking = "refs/remotes/$name/$branch"
                if (tracking == trackingHead) {
                    if (database.isValidRefName(trackingHead)) {
                        database.delete(trackingHead)
                    }
                    return 0
                }
                val trackingId = database.resolve(tracking)
                if (trackingId == null) {
                    err.line("error: Not a valid ref: $tracking")
                    return 1
                }
                val oldId = database.resolve(trackingHead) ?: ObjectId.ZERO
                database.link(trackingHead, tracking)
                writeSetHeadReflog(oldId, trackingId)
                return 0
            }
            "set-branches" -> {
                var add = false
                val values = mutableListOf<String>()
                var afterTerminator = false
                for (argument in positional.drop(1)) {
                    if (afterTerminator) {
                        values.add(argument)
                        continue
                    }
                    when {
                        argument == "--" -> afterTerminator = true
                        matchesLongOption(argument, "add") -> add = true
                        argument == "--no-add" -> add = false
                        argument == "-h" || matchesLongOption(argument, "help") ->
                            throw HelpRequested("remote")
                        argument.startsWith("-") ->
                            unknownOption("remote set-branches", argument)
                        else -> values.add(argument)
                    }
                }
                val name = values.firstOrNull()
                    ?: run {
                        err.line("error: no remote specified")
                        err.line(commandUsage("remote"))
                        return 129
                    }
                reportInvalidRemoteRefspec()?.let { return it }
                if (!exists(name)) {
                    err.line("error: No such remote '$name'")
                    return 2
                }
                if (!add) config.remove("remote", name, "fetch")
                val mirror = config.getBoolean("remote", name, "mirror") ?: false
                for (branch in values.drop(1)) {
                    val spec = if (mirror) {
                        "+refs/$branch:refs/$branch"
                    } else {
                        "+refs/heads/$branch:refs/remotes/$name/$branch"
                    }
                    config.addString("remote", name, "fetch", spec)
                }
                repository.saveConfig()
                return 0
            }
            "get-url" -> {
                var push = false
                var all = false
                val values = mutableListOf<String>()
                for (argument in positional.drop(1)) {
                    when (argument) {
                        "--push" -> push = true
                        "--all" -> all = true
                        else -> values.add(argument)
                    }
                }
                if (values.size != 1) return usageFailure("remote", exitCode = 129)
                val name = values[0]
                if (!exists(name)) {
                    err.line("error: No such remote '$name'")
                    return 2
                }
                val key = if (push) "pushurl" else "url"
                val urls = config.getAll("remote", name, key).ifEmpty {
                    if (push) config.getAll("remote", name, "url") else emptyList()
                }
                if (urls.isEmpty()) {
                    err.line("error: No such remote '$name'")
                    return 2
                }
                for (url in if (all) urls else urls.take(1)) out.line(url)
                return 0
            }
            "set-url" -> {
                var push = false
                val values = mutableListOf<String>()
                for (argument in positional.drop(1)) {
                    when (argument) {
                        "--push" -> push = true
                        "--add", "--delete" -> throw CliFailure(
                            "remote set-url '$argument' is not supported"
                        )
                        else -> values.add(argument)
                    }
                }
                if (values.size != 2) return usageFailure("remote", exitCode = 129)
                val name = values[0]
                val url = values[1]
                if (!exists(name)) {
                    err.line("error: No such remote '$name'")
                    return 2
                }
                config.setString(
                    "remote",
                    name,
                    if (push) "pushurl" else "url",
                    url
                )
                repository.saveConfig()
                return 0
            }
            else -> {
                err.line("error: unknown subcommand: `$command'")
                err.line(commandUsage("remote"))
                return 129
            }
        }
    }

    private fun commandGc(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        err: Output,
        host: CliHost
    ): Int {
        var aggressive = false
        var quiet = false
        var afterTerminator = false
        fun pruneMessage(mode: String): String =
            "gc --prune=$mode is not supported: safe concurrent pruning cannot be " +
                "guaranteed, so the repository was not modified. Run gc without --prune; " +
                "unreachable loose objects are retained."
        fun pruneNotSupported(mode: String): Nothing = throw CliFailure(pruneMessage(mode))
        for (argument in args) {
            if (afterTerminator) throw CliFailure("too many arguments")
            when {
                argument == "--" -> afterTerminator = true
                argument == "--aggressive" -> aggressive = true
                argument == "--prune" -> throw CliFailure(
                    "option --prune is not supported; " + pruneMessage("now")
                )
                argument.startsWith("--prune=") ->
                    pruneNotSupported(argument.substringAfter('='))
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("gc")
                argument.startsWith("-") -> unknownOption("gc", argument)
                else -> throw CliFailure("too many arguments")
            }
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val result = GcService(repository).gc(aggressive, nowEpochSeconds = host.currentEpochSeconds())
        if (!quiet) {
            if (result.packedObjects == 0) {
                err.line("Nothing new to pack.")
            } else {
                val displayPath = result.packPath?.let {
                    displayPackPath(host, workDir, repository, it)
                } ?: ""
                err.line(
                    "Packed ${result.packedObjects} objects into $displayPath " +
                        "(${result.packSize} bytes)."
                )
                err.line("Removed ${result.removedLoose} loose objects.")
            }
            for (warning in result.warnings) {
                err.line("warning: $warning")
            }
        }
        return 0
    }

    private fun commandCountObjects(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        host: CliHost
    ): Int {
        var verbose = false
        var human = false
        for (argument in args) {
            when {
                argument == "-v" || argument == "--verbose" -> verbose = true
                argument == "-H" || argument == "--human-readable" -> human = true
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("count-objects")
                argument.startsWith("--") -> unknownOption("count-objects", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            'v' -> verbose = true
                            'H' -> human = true
                            'h' -> throw HelpRequested("count-objects")
                            else -> unknownOption("count-objects", "-$flag")
                        }
                    }
                }
                else -> throw CliFailure("too many arguments")
            }
        }

        val repository = openRepository(host, workDir, gitDirOption)
        val stats = CountObjects(repository).count()
        out.text(CountObjects.format(stats, verbose = verbose, human = human))
        return 0
    }

    private fun commandVerifyPack(
        args: List<String>,
        workDir: String,
        gitDirOption: String?,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var verbose = false
        var summaryOnly = false
        val indexArguments = mutableListOf<String>()
        var afterTerminator = false
        for (argument in args) {
            if (afterTerminator) {
                indexArguments.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-v" || argument == "--verbose" -> verbose = true
                argument == "-s" || argument == "--stat-only" -> summaryOnly = true
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("verify-pack")
                argument.startsWith("--") -> unknownOption("verify-pack", argument)
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            'v' -> verbose = true
                            's' -> summaryOnly = true
                            else -> unknownOption("verify-pack", "-$flag")
                        }
                    }
                }
                else -> indexArguments.add(argument)
            }
        }
        if (indexArguments.isEmpty()) {
            return usageFailure("verify-pack", exitCode = 129)
        }

        // Git applies the enclosing repository's configuration to verify-pack.
        // Outside a repository (verify-pack can be run anywhere) the primitive
        // defaults still apply.
        val limits = try {
            openRepository(host, workDir, gitDirOption).limits
        } catch (_: RepositoryNotFoundException) {
            null
        }

        var failed = false
        for (requested in indexArguments) {
            var path = resolvePath(host, workDir, requested)
            val requestedName = host.fileName(path)
            if (requestedName?.endsWith(".pack") == true) {
                path = host.resolveSibling(
                    path,
                    requestedName.removeSuffix(".pack") + ".idx"
                )
            }
            if (!host.isRegularFile(path)) {
                err.line("error: '$requested' is not a pack index file")
                failed = true
                continue
            }
            val parent = host.parentPath(path) ?: workDir
            val store = try {
                host.fileStore(parent)
            } catch (exception: Exception) {
                err.line("error: cannot open '$parent': ${exception.message}")
                failed = true
                continue
            }
            val fileName = host.fileName(path)
            if (fileName == null) {
                err.line("error: invalid pack index path: $requested")
                failed = true
                continue
            }
            try {
                val result = if (limits != null) {
                    VerifyPackService(store, limits).verify(fileName)
                } else {
                    VerifyPackService(store).verify(fileName)
                }
                when {
                    summaryOnly -> out.text(
                        VerifyPackService.render(result, verbose = false, summaryOnly = true)
                    )
                    verbose -> out.text(
                        VerifyPackService.render(result, verbose = true, summaryOnly = false)
                    )
                    else -> Unit
                }
            } catch (exception: CorruptPackException) {
                err.line("error: ${exception.message}")
                failed = true
            } catch (exception: UnsupportedPackException) {
                err.line("error: ${exception.message}")
                failed = true
            } catch (exception: NoSuchFileException) {
                err.line("error: ${exception.message}")
                failed = true
            }
        }
        return if (failed) 1 else 0
    }

    /**
     * Resolves a `file://` URL to a local path. Returns null for non-file URLs
     * and for file URLs naming a remote host.
     */
    private fun localPathFromFileUrl(
        host: CliHost,
        url: String,
        workDir: String
    ): String? {
        if (!url.startsWith("file://", ignoreCase = true)) return null
        val rest = url.substring("file://".length)
        val encodedPath = when {
            rest.startsWith("/") -> rest
            rest.equals("localhost", ignoreCase = true) -> "/"
            rest.startsWith("localhost/", ignoreCase = true) ->
                "/" + rest.substring("localhost/".length)
            else -> return null
        }
        val decoded = percentDecodePath(encodedPath)
        if (decoded.isEmpty()) return null
        val windows = host.env["OS"]?.equals("Windows_NT", ignoreCase = true) == true
        val path = if (
            windows && decoded.length >= 4 && decoded[0] == '/' &&
            decoded[2] == ':' && decoded[3] == '/'
        ) {
            decoded.drop(1)
        } else {
            decoded
        }
        return host.normalizePath(host.resolvePath(workDir, path))
    }

    private fun percentDecodePath(text: String): String {
        val bytes = ArrayList<Byte>(text.length)
        var index = 0
        while (index < text.length) {
            val character = text[index]
            if (character == '%' && index + 2 < text.length) {
                val high = hexValue(text[index + 1])
                val low = hexValue(text[index + 2])
                if (high >= 0 && low >= 0) {
                    bytes.add(((high shl 4) or low).toByte())
                    index += 3
                    continue
                }
            }
            for (byte in character.toString().encodeToByteArray()) bytes.add(byte)
            index++
        }
        return bytes.toByteArray().decodeToString()
    }

    private fun hexValue(character: Char): Int = when (character) {
        in '0'..'9' -> character - '0'
        in 'a'..'f' -> character - 'a' + 10
        in 'A'..'F' -> character - 'A' + 10
        else -> -1
    }

    private fun commandClone(
        args: List<String>,
        workDir: String,
        out: Output,
        err: Output,
        host: CliHost
    ): Int {
        var bare = false
        var quiet = false
        var noCheckout = false
        var branch: String? = null
        var afterTerminator = false
        val positional = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val argument = args[index]
            if (afterTerminator) {
                positional.add(argument)
                index++
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--bare" -> bare = true
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "--no-checkout" || argument == "-n" -> noCheckout = true
                argument == "-b" || argument == "--branch" -> {
                    branch = requiredOptionValue(args, index, argument)
                    index++
                }
                argument.startsWith("-b") && argument.length > 2 ->
                    branch = argument.substring(2)
                argument.startsWith("--branch=") -> branch = argument.substringAfter('=')
                argument == "-h" || argument == "--help" ->
                    throw HelpRequested("clone")
                argument.startsWith("-") -> unknownOption("clone", argument)
                else -> positional.add(argument)
            }
            index++
        }
        if (positional.isEmpty() || positional.size > 2) {
            return usageFailure("clone", exitCode = 129)
        }

        val sourceArgument = positional[0]
        val fileSourcePath = localPathFromFileUrl(host, sourceArgument, workDir)
        if (fileSourcePath == null &&
            (sourceArgument.contains("://") || sourceArgument.startsWith("git@"))
        ) {
            throw CliFailure(
                "unsupported clone URL '$sourceArgument': local filesystem paths only"
            )
        }
        val sourcePath = fileSourcePath ?: resolvePath(host, workDir, sourceArgument)
        fun fileUrlCloneFailure() {
            val directory = positional.getOrNull(1)
                ?: defaultCloneDirectory(host, sourceArgument, bare)
            if (!quiet) err.line("Cloning into '$directory'...")
            err.line("fatal: '$sourcePath' does not appear to be a git repository")
            err.line("fatal: Could not read from remote repository.")
            err.line("")
            err.line("Please make sure you have the correct access rights")
            err.line("and the repository exists.")
        }
        if (!host.pathExists(sourcePath)) {
            if (fileSourcePath != null) {
                fileUrlCloneFailure()
                return 128
            }
            throw CliFailure("repository '$sourceArgument' does not exist")
        }
        if (!host.isDirectory(sourcePath)) {
            if (fileSourcePath != null) {
                fileUrlCloneFailure()
                return 128
            }
            throw CliFailure("repository '$sourceArgument' is not a directory")
        }
        val source = try {
            host.openRepositoryAt(sourcePath)
        } catch (failure: Exception) {
            if (fileSourcePath != null) {
                fileUrlCloneFailure()
                return 128
            }
            throw failure
        }

        val directory = positional.getOrNull(1)
            ?: defaultCloneDirectory(host, sourceArgument, bare)
        val target = resolvePath(host, workDir, directory)
        val destinationExisted = host.pathExists(target)
        if (destinationExisted) {
            if (!host.isDirectory(target)) {
                throw CliFailure(
                    "destination path '$directory' already exists and is not a directory"
                )
            }
            if (host.listDirectory(target).isNotEmpty()) {
                throw CliFailure(
                    "destination path '$directory' already exists and is not an empty directory"
                )
            }
        }

        val parent = host.parentPath(target) ?: workDir
        host.createDirectories(parent)
        if (!quiet) err.line("Cloning into '$directory'...")

        // Always build in a sibling directory and publish with one rename. For a
        // pre-existing empty destination the rename atomically replaces the
        // empty directory; if another process put a file there in the meantime,
        // the rename fails and that file is preserved.
        val staging = host.createTempDirectory(
            parent,
            ".${host.fileName(target) ?: "repository"}.kgit-clone-"
        )
        var published = false
        try {
            val workTreeStore = if (bare) null else host.fileStore(staging)
            val gitDirStore = if (bare) {
                host.fileStore(staging)
            } else {
                host.fileStore(host.resolvePath(staging, ".git"))
            }
            CloneService.clone(
                source = source,
                targetGitDir = gitDirStore,
                targetWorkTree = workTreeStore,
                bare = bare,
                sourceUrl = if (fileSourcePath != null) {
                    sourceArgument
                } else {
                    sourcePath.replace('\\', '/')
                },
                ident = reflogIdentity(host, source),
                ownsDestination = true,
                branch = branch,
                noCheckout = noCheckout,
                defaultBranch = callerConfig(
                    host,
                    workDir,
                    if (bare) target else host.resolvePath(target, ".git")
                ).getString(
                    "init",
                    null,
                    "defaultBranch"
                )
            )
            host.atomicMove(staging, target, replaceExisting = destinationExisted)
            published = true
            host.openRepositoryAt(target)
            if (!quiet) err.line("done.")
            return 0
        } catch (failure: Throwable) {
            // Only ever remove the staging tree. The requested destination is
            // either untouched or was atomically replaced on success.
            if (!published) host.deleteRecursively(staging)
            throw failure
        }
    }

    /**
     * Reads the configuration layers that belong to the caller of `clone`:
     * system and global config plus `-c`/environment overrides. A detached
     * clone source's own local config must not influence `init.defaultBranch`.
     */
    private fun callerConfig(host: CliHost, workDir: String, gitDir: String): GitConfig {
        // The shared loader expands include.path / includeIf against the
        // caller's files. An empty GIT_CONFIG_GLOBAL disables every global
        // layer in Git, so point the loader at the working directory (a
        // directory cannot be parsed as config) until Repository.kt applies
        // the same rule on every platform.
        val configHost = if (host.env["GIT_CONFIG_GLOBAL"] == "") {
            val noGlobal = object : CliHost by host {
                override val env: Map<String, String> =
                    host.env + ("GIT_CONFIG_GLOBAL" to ".")
            }
            noGlobal.gitConfigHost(workDir)
        } else {
            host.gitConfigHost(workDir)
        }
        val fallbacks = configHost.loadExternalConfigs(gitDir)
        val combined = GitConfig().withFallbacks(fallbacks)
        val overrides = (host as? ConfigOverrideCliHost)?.overrides ?: emptyList()
        if (overrides.isNotEmpty()) {
            val commandLine = GitConfig()
            for ((rawKey, value) in overrides) {
                val key = parseConfigKey(rawKey)
                commandLine.addString(key.section, key.subsection, key.key, value)
            }
            combined.withOverrides(listOf(commandLine))
        }
        return combined
    }

    /**
     * Implements Git's `guess_dir_name` for local clone sources.
     *
     * Trailing separators are ignored, and a final `.git` component or suffix
     * is removed for a non-bare clone. A bare clone keeps the `.git` suffix and
     * adds one when the source basename does not already have it, matching
     * `git clone --bare ../sources/repo` -> `repo.git`.
     * `.` and `..` are returned unchanged so the normal destination checks
     * report the same "already exists" error as Git instead of inventing a
     * different directory name.
     */
    private fun defaultCloneDirectory(host: CliHost, source: String, bare: Boolean): String {
        var raw = source
        while (raw.length > 1 && raw.endsWith('/')) raw = raw.dropLast(1)
        if (raw == "." || raw == "..") return raw

        var name = host.fileName(raw) ?: throw CliFailure(NO_DIRECTORY_NAME_GUESSED)
        if (name == ".git") {
            // A source naming the Git directory itself uses the directory that
            // contains it: `clone ../g1/.git` produces `g1` (or `g1.git` for a
            // bare clone when that directory does not already end in .git).
            val parent = host.parentPath(raw) ?: throw CliFailure(NO_DIRECTORY_NAME_GUESSED)
            name = host.fileName(parent) ?: throw CliFailure(NO_DIRECTORY_NAME_GUESSED)
        }
        if (name == "." || name == "..") return name
        if (bare) {
            if (!name.endsWith(".git")) name += ".git"
        } else if (name.endsWith(".git")) {
            name = name.dropLast(".git".length)
        }
        if (name.isEmpty()) throw CliFailure(NO_DIRECTORY_NAME_GUESSED)
        return name
    }

    private fun commitSubject(repository: Repository, id: ObjectId): String {
        return try {
            val raw = repository.objectDatabase.readRaw(id)
            if (raw.type == ObjectType.COMMIT) {
                CommitMessage.subject(Commit.parse(raw.data).message)
            } else {
                ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun reflogIdentity(
        host: CliHost,
        repository: Repository
    ): PersonIdent {
        return try {
            IdentityResolver(
                repository.config,
                host.env,
                host.currentEpochSeconds(),
                host.currentOffsetMinutes()
            ).resolveCommitter()
        } catch (_: IdentityException) {
            val name = repository.config.getString("user", null, "name")
                ?.takeIf { it.isNotBlank() }
                ?: "kGit"
            val email = repository.config.getString("user", null, "email")
                ?.takeIf { it.isNotBlank() }
                ?: "kgit@localhost"
            PersonIdent(
                name,
                email,
                host.currentEpochSeconds(),
                host.currentOffsetMinutes()
            )
        }
    }

    /**
     * One `ls-files` record.
     *
     * [pathBytes] is authoritative for output. Index entries copy their raw
     * bytes, so `-z` and quoted output are byte-exact even for non-UTF-8 names.
     * Untracked paths still come from [org.kgit.core.fs.FileStore] as Strings
     * and are therefore only byte-exact when the host name is valid UTF-8.
     */
    private data class LsItem(
        val path: String,
        val pathBytes: ByteArray,
        /** The index entry for cached/modified/deleted output, `null` for others. */
        val entry: DirCacheEntry?
    )

    private fun comparePathBytes(left: ByteArray, right: ByteArray): Int {
        val common = minOf(left.size, right.size)
        var index = 0
        while (index < common) {
            val a = left[index].toInt() and 0xFF
            val b = right[index].toInt() and 0xFF
            if (a != b) return a - b
            index++
        }
        return left.size - right.size
    }

    /**
     * Returns the invocation directory relative to the working-tree root, or
     * `""` when the repository has no working tree or the directory is outside
     * it (for example with `--git-dir`).
     */
    private fun invocationPrefix(
        host: CliHost,
        workDir: String,
        repository: Repository
    ): String {
        val root = host.workTreePath(repository) ?: return ""
        val directory = host.normalizePath(workDir)
        if (host.isSamePath(directory, root)) return ""
        if (!host.pathStartsWith(directory, root)) return ""
        return host.relativePath(root, directory)
    }

    /**
     * Resolves command-line pathspecs against the invocation directory.
     *
     * `..` is allowed while the result stays inside the working tree and is
     * rejected once it would escape. Wildcards, backslash escapes and a
     * trailing `/` (directory-only) are preserved for [Pathspec]. An empty
     * pathspec is rejected because Git does not treat it as "all paths".
     */
    private fun resolvePathspecs(
        pathspecs: List<String>,
        prefix: String
    ): List<String> = pathspecs.map { resolvePathspec(prefix, it) }

    private fun resolvePathspec(prefix: String, value: String): String {
        if ('\u0000' in value) throw CliFailure("path must not contain NUL: $value")
        if (value.isEmpty()) {
            throw CliFailure(
                "empty string is not a valid pathspec. " +
                    "please use . instead if you meant to match all paths"
            )
        }
        if (value.startsWith("/") ||
            (value.length >= 2 && value[1] == ':' && value[0].isLetter())
        ) {
            throw CliFailure("absolute paths are not allowed: $value")
        }

        val directoryOnly = value.endsWith("/")
        val components = ArrayList<String>()
        for (component in prefix.split('/')) {
            if (component.isNotEmpty()) components.add(component)
        }
        // Components from the invocation directory are escaped so wildcard
        // characters in a directory name cannot select sibling paths. Only the
        // user-supplied component keeps pathspec syntax.
        var literalPrefixLength = components.size
        for (component in value.split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> {
                    if (components.isEmpty()) {
                        throw CliFailure("pathspec '$value' is outside the repository")
                    }
                    components.removeAt(components.lastIndex)
                    if (literalPrefixLength > components.size) {
                        literalPrefixLength = components.size
                    }
                }
                else -> components.add(component)
            }
        }
        // Directory-only pathspecs are literal prefixes, and `.`/`..` name
        // the invocation directory itself. Escape sequences would make those
        // prefixes compare against the backslashes instead of real names, so
        // use the raw components for them. Other patterns keep the escaped
        // prefix so wildcard matching still treats the cwd literally.
        val navigationOnly = value.split('/').all {
            it.isEmpty() || it == "." || it == ".."
        }
        if (directoryOnly || navigationOnly) {
            val raw = components.joinToString("/")
            if (raw.isEmpty()) return "."
            // `.` and `..` name a directory, so they behave like a trailing
            // slash: only paths below that literal directory are selected.
            return "$raw/"
        }
        val resolved = components.withIndex().joinToString("/") { (index, component) ->
            if (index < literalPrefixLength) {
                Pathspec.escapeLiteral(component)
            } else {
                component
            }
        }
        if (resolved.isEmpty()) return "."
        return resolved
    }

    /**
     * Renders repository-relative [pathBytes] relative to [prefixBytes].
     *
     * Both inputs are raw path bytes rather than Strings so non-UTF-8 index
     * paths survive prefix trimming. Components are compared byte-for-byte.
     */
    private fun displayPathBytes(pathBytes: ByteArray, prefixBytes: ByteArray): ByteArray {
        if (prefixBytes.isEmpty()) return pathBytes
        if (pathBytes.contentEquals(prefixBytes)) return ".".encodeToByteArray()
        if (pathBytes.size > prefixBytes.size &&
            pathBytes[prefixBytes.size] == '/'.code.toByte() &&
            hasBytePrefix(pathBytes, prefixBytes)
        ) {
            return pathBytes.copyOfRange(prefixBytes.size + 1, pathBytes.size)
        }
        val directory = splitPathBytes(prefixBytes)
        val target = splitPathBytes(pathBytes)
        var common = 0
        while (common < directory.size && common < target.size &&
            directory[common].contentEquals(target[common])
        ) {
            common++
        }
        val display = ByteArrayBuilder(pathBytes.size + 8)
        var component = 0
        repeat(directory.size - common) {
            if (component++ > 0) display.writeByte('/'.code)
            display.writeAscii("..")
        }
        for (index in common until target.size) {
            if (component++ > 0) display.writeByte('/'.code)
            display.write(target[index])
        }
        return display.toByteArray()
    }

    private fun hasBytePrefix(bytes: ByteArray, prefix: ByteArray): Boolean {
        for (index in prefix.indices) {
            if (bytes[index] != prefix[index]) return false
        }
        return true
    }

    private fun splitPathBytes(bytes: ByteArray): List<ByteArray> {
        val components = ArrayList<ByteArray>()
        var start = 0
        var index = 0
        while (index <= bytes.size) {
            if (index == bytes.size || bytes[index] == '/'.code.toByte()) {
                if (index > start) {
                    components.add(bytes.copyOfRange(start, index))
                }
                start = index + 1
            }
            index++
        }
        return components
    }

    private fun requiredOptionValue(args: List<String>, index: Int, option: String): String =
        args.getOrNull(index + 1) ?: throw CliFailure(
            "option $option requires a value",
            exitCode = 129,
            prefix = "error"
        )

    private fun parseCount(value: String): Int {
        val count = value.toIntOrNull()
            ?: throw CliFailure("invalid count: $value")
        // Git treats a negative -n/--max-count value as "no limit".
        if (count < 0) return Int.MAX_VALUE
        return count
    }

    private fun parseUntrackedMode(value: String): UntrackedFilesMode =
        UntrackedFilesMode.parse(value)
            ?: throw CliFailure(
                "invalid untracked-files mode '$value' (expected no, normal or all)"
            )

    private fun readMessageFile(
        host: CliHost,
        name: String,
        workDir: String
    ): ByteArray {
        if (name == "-") return host.readStdin()
        val path = resolvePath(host, workDir, name)
        if (!host.isRegularFile(path)) {
            throw CliFailure("could not read message file '$name'")
        }
        return try {
            host.readFile(path)
        } catch (exception: Exception) {
            throw CliFailure("could not read message file '$name': ${exception.message}")
        }
    }

    /**
     * Prints Git's commit summary: the changed-file and line-count line,
     * followed by create/delete/rename/mode-change lines for each entry.
     */
    private fun printCommitSummary(
        out: Output,
        repository: Repository,
        previousTree: ObjectId?,
        newTree: ObjectId
    ) {
        val entries = DiffService(repository).treeToTree(previousTree, newTree)
        if (entries.isEmpty()) return
        val stat = UnifiedDiffFormatter(UnifiedDiffOptions(stat = true))
            .format(entries)
            .decodeToString()
        val summaryLine = stat.trimEnd('\n').substringAfterLast('\n')
        if (summaryLine.isNotEmpty()) out.line(summaryLine)
        val quotePaths = repository.config.getBoolean("core", null, "quotepath") ?: true
        fun display(bytes: ByteArray): String =
            GitPathQuote.quote(bytes, quotePaths).decodeToString()
        fun modeText(mode: FileMode?): String =
            (mode ?: FileMode.REGULAR_FILE).toString().padStart(6, '0')
        for (entry in entries) {
            val line = when (entry.status) {
                DiffStatus.ADDED ->
                    " create mode ${modeText(entry.newMode)} ${display(entry.pathBytes)}"
                DiffStatus.DELETED ->
                    " delete mode ${modeText(entry.oldMode)} ${display(entry.pathBytes)}"
                DiffStatus.RENAMED ->
                    " rename ${display(entry.oldPathBytes ?: entry.pathBytes)} => " +
                        "${display(entry.pathBytes)} (${entry.similarity ?: 100}%)"
                else -> {
                    val oldMode = entry.oldMode
                    val newMode = entry.newMode
                    if (oldMode != null && newMode != null && oldMode != newMode) {
                        " mode change ${modeText(oldMode)} => ${modeText(newMode)} " +
                            display(entry.pathBytes)
                    } else {
                        null
                    }
                }
            }
            if (line != null) out.line(line)
        }
    }

    private fun headTreeId(repository: Repository): ObjectId? {
        val head = repository.headCommitId() ?: return null
        val raw = repository.objectDatabase.readRaw(head)
        if (raw.type != ObjectType.COMMIT) {
            throw CliFailure("HEAD points at ${head.name()}, which is not a commit")
        }
        return Commit.parse(raw.data).tree
    }

    private fun treeItemsForCommit(
        repository: Repository,
        commitId: ObjectId
    ): Map<String, TreeItem> {
        val raw = repository.objectDatabase.readRaw(commitId)
        if (raw.type != ObjectType.COMMIT) {
            throw CliFailure("object ${commitId.name()} is not a commit")
        }
        val commit = Commit.parse(raw.data)
        return TreeFlattener(repository.objectDatabase)
            .flatten(commit.tree)
            .associateBy { it.path }
    }

    private sealed class LogPretty {
        abstract val multiline: Boolean
        abstract val blankBeforeDiff: Boolean

        data class Oneline(val fullHash: Boolean) : LogPretty() {
            override val multiline: Boolean get() = false
            override val blankBeforeDiff: Boolean get() = false
        }

        data class Format(val text: String, val terminator: Boolean) : LogPretty() {
            override val multiline: Boolean get() = false
            override val blankBeforeDiff: Boolean get() = terminator
        }

        data class Preset(val name: String) : LogPretty() {
            override val multiline: Boolean
                get() = name != "reference"
            override val blankBeforeDiff: Boolean get() = true
        }
    }

    private enum class LogDateStyle {
        DEFAULT,
        ISO,
        ISO_STRICT,
        SHORT,
        RAW,
        UNIX,
        RELATIVE,
        LOCAL,
        RFC2822
    }

    private enum class DiffDisplay {
        NONE,
        PATCH,
        STAT,
        NAME_ONLY,
        NAME_STATUS
    }

    private fun parsePrettyValue(value: String): LogPretty = when {
        value.startsWith("format:") ->
            LogPretty.Format(value.removePrefix("format:"), terminator = false)
        value.startsWith("tformat:") ->
            LogPretty.Format(value.removePrefix("tformat:"), terminator = true)
        value == "oneline" -> LogPretty.Oneline(fullHash = true)
        value in PRETTY_PRESETS -> LogPretty.Preset(value)
        // Git treats a value containing a placeholder as a literal format and
        // rejects any other unknown preset name.
        '%' in value -> LogPretty.Format(value, terminator = true)
        else -> throw CliFailure("invalid --pretty format: $value")
    }

    private fun parseDateStyle(value: String): LogDateStyle = when (value) {
        "default" -> LogDateStyle.DEFAULT
        "iso", "iso8601" -> LogDateStyle.ISO
        "iso-strict", "iso8601-strict" -> LogDateStyle.ISO_STRICT
        "short" -> LogDateStyle.SHORT
        "raw" -> LogDateStyle.RAW
        "unix" -> LogDateStyle.UNIX
        "relative" -> LogDateStyle.RELATIVE
        "local" -> LogDateStyle.LOCAL
        "rfc2822", "rfc-2822" -> LogDateStyle.RFC2822
        else -> throw CliFailure("unknown date format $value")
    }

    /**
     * Writes one commit in a `--pretty` preset and reports whether it printed a
     * message. The return value controls the blank line Git puts between
     * adjacent multi-line entries when there is no patch output.
     */
    private fun printGraphText(
        graph: LogGraph,
        out: Output,
        text: String,
        terminator: Boolean
    ) {
        val body = text.removeSuffix("\n")
        val lines = if (body.isEmpty() && text.isEmpty()) emptyList() else body.split('\n')
        for ((index, line) in lines.withIndex()) {
            val prefix = when {
                index == 0 -> graph.commitLine()
                graph.hasPendingLines() -> graph.nextLine()
                else -> graph.paddingLine()
            }
            out.line(prefix + line)
        }
        while (graph.hasPendingLines()) out.line(graph.nextLine())
        if (lines.isEmpty() && terminator) out.line(graph.commitLine())
    }

    private class StringBuilderCliOutput(
        private val builder: StringBuilder
    ) : CliOutput {
        override fun writeBytes(data: ByteArray) {
            builder.append(data.decodeToString())
        }

        override fun flush() = Unit
    }

    private fun printPrettyCommit(
        out: Output,
        repository: Repository,
        revCommit: RevCommit,
        preset: String,
        dateStyle: LogDateStyle?,
        decorations: RefDecorations,
        nowEpochSeconds: Long,
        localOffsetMinutes: Int
    ) {
        val commit = revCommit.commit
        val message = commit.message.trimEnd('\n')
        when (preset) {
            "oneline" -> {
                out.line("${revCommit.id.name()} ${displaySubject(commit.message)}")
                return
            }
            "reference" -> {
                val date = formatGitDate(
                    dateStyle ?: LogDateStyle.SHORT,
                    commit.author.whenSeconds,
                    commit.author.tzOffsetMinutes,
                    nowEpochSeconds,
                    localOffsetMinutes
                )
                out.line(
                    "${abbreviate(repository, revCommit.id, 7)} " +
                        "(${displaySubject(commit.message)}, $date)"
                )
                return
            }
            "email" -> {
                printEmailCommit(out, revCommit, message)
                return
            }
            "raw" -> {
                out.line("commit ${revCommit.id.name()}")
                out.line("tree ${commit.tree.name()}")
                for (parent in commit.parents) out.line("parent ${parent.name()}")
                out.line("author ${commit.author.toGitString()}")
                out.line("committer ${commit.committer.toGitString()}")
                commit.encoding?.let { out.line("encoding $it") }
                printIndentedMessage(out, message)
                return
            }
        }

        out.line("commit ${revCommit.id.name()}")
        if (commit.parents.size > 1) {
            out.line(
                "Merge: " + commit.parents.joinToString(" ") { abbreviateId(it, 7) }
            )
        }
        when (preset) {
            "short" -> {
                out.line("Author: ${commit.author.name} <${commit.author.email}>")
                printFirstParagraph(out, message)
            }
            "medium" -> {
                out.line("Author: ${commit.author.name} <${commit.author.email}>")
                out.line(
                    "Date:   " + formatGitDate(
                        dateStyle,
                        commit.author.whenSeconds,
                        commit.author.tzOffsetMinutes,
                        nowEpochSeconds,
                        localOffsetMinutes
                    )
                )
                printIndentedMessage(out, message)
            }
            "full" -> {
                out.line("Author: ${commit.author.name} <${commit.author.email}>")
                out.line("Commit: ${commit.committer.name} <${commit.committer.email}>")
                printIndentedMessage(out, message)
            }
            "fuller" -> {
                out.line("Author:     ${commit.author.name} <${commit.author.email}>")
                out.line(
                    "AuthorDate: " + formatGitDate(
                        dateStyle,
                        commit.author.whenSeconds,
                        commit.author.tzOffsetMinutes,
                        nowEpochSeconds,
                        localOffsetMinutes
                    )
                )
                out.line(
                    "Commit:     ${commit.committer.name} <${commit.committer.email}>"
                )
                out.line(
                    "CommitDate: " + formatGitDate(
                        dateStyle,
                        commit.committer.whenSeconds,
                        commit.committer.tzOffsetMinutes,
                        nowEpochSeconds,
                        localOffsetMinutes
                    )
                )
                printIndentedMessage(out, message)
            }
            else -> throw CliFailure("invalid --pretty format: $preset")
        }
    }

    private fun printIndentedMessage(out: Output, message: String) {
        if (message.isEmpty()) return
        out.line()
        for (line in message.split('\n')) out.line("    $line")
    }

    private fun printFirstParagraph(out: Output, message: String) {
        val lines = ArrayList<String>()
        for (line in message.split('\n')) {
            val trimmed = line.trimEnd(' ', '\t', '\r')
            if (trimmed.isEmpty()) {
                if (lines.isNotEmpty()) break
                continue
            }
            lines.add(trimmed)
        }
        if (lines.isEmpty()) return
        out.line()
        for (line in lines) out.line("    $line")
    }

    private fun printEmailCommit(
        out: Output,
        revCommit: RevCommit,
        message: String
    ) {
        val commit = revCommit.commit
        val subject = displaySubject(commit.message)
        val body = messageBody(commit.message)
        val from = encodeMimeHeader(commit.author.name)
        out.line("From ${revCommit.id.name()} Mon Sep 17 00:00:00 2001")
        out.line("From: $from <${commit.author.email}>")
        out.line(
            "Date: " + formatGitDate(
                LogDateStyle.RFC2822,
                commit.author.whenSeconds,
                commit.author.tzOffsetMinutes,
                0L
            )
        )
        out.line("Subject: [PATCH] ${encodeMimeHeader(subject)}")
        if (hasNonAscii(subject) || hasNonAscii(body)) {
            out.line("MIME-Version: 1.0")
            out.line("Content-Type: text/plain; charset=UTF-8")
            out.line("Content-Transfer-Encoding: 8bit")
        }
        out.line()
        if (body.isNotEmpty()) out.text(body)
    }

    /**
     * Extracts the part of a commit message after its first paragraph, matching
     * Git's `%b` and the body of `--pretty=email`.
     */
    private fun messageBody(message: String): String {
        val separator = message.indexOf("\n\n")
        if (separator < 0) return ""
        return message.substring(separator + 2)
    }

    private fun hasNonAscii(text: String): Boolean = text.any { it.code > 0x7f }

    /**
     * RFC 2047 Q-encoding for a header value. Git only encodes a value when it
     * contains non-ASCII text; ASCII-only values are written verbatim.
     */
    private fun encodeMimeHeader(value: String): String {
        if (!hasNonAscii(value)) return value
        val builder = StringBuilder("=?UTF-8?q?")
        for (byte in value.encodeToByteArray()) {
            val code = byte.toInt() and 0xff
            val character = code.toChar()
            if (character in 'a'..'z' || character in 'A'..'Z' ||
                character in '0'..'9' || character in "!*+-/"
            ) {
                builder.append(character)
            } else {
                builder.append('=')
                builder.append(HEX_UPPER[code ushr 4])
                builder.append(HEX_UPPER[code and 0x0f])
            }
        }
        builder.append("?=")
        return builder.toString()
    }

    private fun formatGitDate(
        style: LogDateStyle?,
        epochSeconds: Long,
        offsetMinutes: Int,
        nowEpochSeconds: Long,
        localOffsetMinutes: Int = offsetMinutes
    ): String {
        val civil = GitDate.civil(epochSeconds, offsetMinutes)
        return when (style ?: LogDateStyle.DEFAULT) {
            LogDateStyle.DEFAULT -> GitDate.formatDefault(epochSeconds, offsetMinutes)
            LogDateStyle.ISO -> GitDate.formatIso(epochSeconds, offsetMinutes)
            LogDateStyle.ISO_STRICT -> buildString {
                append(civil.year.toString().padStart(4, '0'))
                append('-')
                append(twoDigits(civil.month))
                append('-')
                append(twoDigits(civil.day))
                append('T')
                append(twoDigits(civil.hour))
                append(':')
                append(twoDigits(civil.minute))
                append(':')
                append(twoDigits(civil.second))
                if (offsetMinutes == 0) {
                    append('Z')
                } else {
                    append(formatOffsetWithColon(offsetMinutes))
                }
            }
            LogDateStyle.SHORT -> buildString {
                append(civil.year.toString().padStart(4, '0'))
                append('-')
                append(twoDigits(civil.month))
                append('-')
                append(twoDigits(civil.day))
            }
            LogDateStyle.RAW -> "$epochSeconds ${GitDate.formatOffset(offsetMinutes)}"
            LogDateStyle.UNIX -> epochSeconds.toString()
            LogDateStyle.RELATIVE -> relativeDate(epochSeconds, nowEpochSeconds)
            LogDateStyle.LOCAL -> {
                val local = GitDate.civil(epochSeconds, localOffsetMinutes)
                buildString {
                    append(WEEKDAY_NAMES[local.dayOfWeek])
                    append(' ')
                    append(MONTH_NAMES[local.month - 1])
                    append(' ')
                    append(local.day)
                    append(' ')
                    append(twoDigits(local.hour))
                    append(':')
                    append(twoDigits(local.minute))
                    append(':')
                    append(twoDigits(local.second))
                    append(' ')
                    append(local.year)
                }
            }
            LogDateStyle.RFC2822 -> buildString {
                append(WEEKDAY_NAMES[civil.dayOfWeek])
                append(", ")
                append(civil.day)
                append(' ')
                append(MONTH_NAMES[civil.month - 1])
                append(' ')
                append(civil.year)
                append(' ')
                append(twoDigits(civil.hour))
                append(':')
                append(twoDigits(civil.minute))
                append(':')
                append(twoDigits(civil.second))
                append(' ')
                append(GitDate.formatOffset(offsetMinutes))
            }
        }
    }

    private fun relativeDate(epochSeconds: Long, nowEpochSeconds: Long): String {
        val difference = nowEpochSeconds - epochSeconds
        if (difference < 0) return "in the future"
        fun amount(unit: Long): Long = (difference + unit / 2) / unit
        return when {
            difference < 90 -> "$difference second${plural(difference)} ago"
            difference < 90 * 60 ->
                "${amount(60)} minute${plural(amount(60))} ago"
            difference < 36 * 3600 ->
                "${amount(3600)} hour${plural(amount(3600))} ago"
            difference < 14 * 86400 ->
                "${amount(86400)} day${plural(amount(86400))} ago"
            difference < 70 * 86400 ->
                "${amount(7 * 86400)} week${plural(amount(7 * 86400))} ago"
            difference < 365 * 86400 ->
                "${amount(30 * 86400)} month${plural(amount(30 * 86400))} ago"
            else -> {
                val year = 365L * 86400L
                var years = difference / year
                var months = (difference - years * year + 15 * 86400) / (30 * 86400)
                if (months == 12L) {
                    years++
                    months = 0
                }
                if (months == 0L) {
                    "$years year${plural(years)} ago"
                } else {
                    "$years year${plural(years)}, " +
                        "$months month${plural(months)} ago"
                }
            }
        }
    }

    private fun plural(value: Long): String = if (value == 1L) "" else "s"

    private fun twoDigits(value: Int): String =
        if (value in 0..9) "0$value" else value.toString()

    private fun formatOffsetWithColon(offsetMinutes: Int): String {
        val offset = GitDate.formatOffset(offsetMinutes)
        return offset.substring(0, 3) + ":" + offset.substring(3)
    }

    /**
     * Ref decorations for `%D` / `%d`. Git lists HEAD first, then every ref at
     * the commit in reverse lexicographic order, using `tag: ` for tags and the
     * short name for heads and remotes.
     */
    private class RefDecorations(repository: Repository) {
        private val namesByCommit = HashMap<ObjectId, MutableList<String>>()
        private val head = repository.refDatabase.head()
        private val headId = repository.refDatabase.resolve("HEAD")
        private val headTarget = (head as? SymbolicRef)?.target
        private val headLabel = when (head) {
            is SymbolicRef -> {
                if (head.target.startsWith("refs/heads/")) {
                    "HEAD -> ${head.target.removePrefix("refs/heads/")}"
                } else {
                    "HEAD"
                }
            }
            else -> "HEAD"
        }

        init {
            val entries = ArrayList<Pair<String, ObjectId>>()
            for (ref in repository.refDatabase.list("refs/")) {
                // The branch HEAD points at is rendered as "HEAD -> branch"
                // instead of being listed twice.
                if (ref.name == headTarget) continue
                var id = try {
                    repository.refDatabase.resolve(ref.name)
                } catch (_: Exception) {
                    null
                } ?: continue
                if (ref.name.startsWith("refs/tags/")) {
                    // Git decorates the commit an annotated tag ultimately
                    // points at, not the tag object itself.
                    var peeled = true
                    while (peeled) {
                        peeled = false
                        val raw = try {
                            repository.objectDatabase.readRaw(id)
                        } catch (_: Exception) {
                            break
                        }
                        if (raw.type == ObjectType.TAG) {
                            id = Tag.parse(raw.data).objectId
                            peeled = true
                        }
                    }
                }
                entries.add(ref.name to id)
            }
            entries.sortByDescending { it.first }
            for ((name, id) in entries) {
                namesByCommit.getOrPut(id) { ArrayList() }.add(displayName(name))
            }
        }

        fun names(commit: ObjectId): List<String> {
            val result = ArrayList<String>()
            if (headId == commit) result.add(headLabel)
            namesByCommit[commit]?.let(result::addAll)
            return result
        }

        private fun displayName(name: String): String = when {
            name.startsWith("refs/tags/") ->
                "tag: ${name.removePrefix("refs/tags/")}"
            name.startsWith("refs/heads/") -> name.removePrefix("refs/heads/")
            name.startsWith("refs/remotes/") -> name.removePrefix("refs/remotes/")
            else -> name.removePrefix("refs/")
        }
    }

    /**
     * Git's `%s`: the first paragraph, joined with spaces, with trailing
     * whitespace removed from each line. Leading whitespace is preserved, so a
     * message beginning with two spaces keeps them.
     */
    private fun displaySubject(
        message: String,
        trimTrailingWhitespace: Boolean = true
    ): String {
        val parts = ArrayList<String>()
        for (line in message.split('\n')) {
            val trimmed = if (trimTrailingWhitespace) {
                line.trimEnd(' ', '\t', '\r')
            } else {
                line.trimEnd('\r')
            }
            if (trimmed.isBlank()) {
                if (parts.isNotEmpty()) break
                continue
            }
            parts.add(trimmed)
        }
        return parts.joinToString(" ")
    }

    private fun formatCommit(
        repository: Repository,
        revCommit: RevCommit,
        format: String,
        dateStyle: LogDateStyle?,
        decorations: RefDecorations,
        nowEpochSeconds: Long,
        localOffsetMinutes: Int
    ): String {
        val commit = revCommit.commit
        val result = StringBuilder()
        var index = 0
        while (index < format.length) {
            val character = format[index]
            if (character != '%') {
                result.append(character)
                index++
                continue
            }
            if (index + 1 >= format.length) {
                result.append('%')
                break
            }
            val authorDate = {
                formatGitDate(
                    dateStyle,
                    commit.author.whenSeconds,
                    commit.author.tzOffsetMinutes,
                    nowEpochSeconds,
                    localOffsetMinutes
                )
            }
            val committerDate = {
                formatGitDate(
                    dateStyle,
                    commit.committer.whenSeconds,
                    commit.committer.tzOffsetMinutes,
                    nowEpochSeconds,
                    localOffsetMinutes
                )
            }
            when {
                format.startsWith("an", index + 1) -> {
                    result.append(commit.author.name)
                    index += 3
                }
                format.startsWith("ae", index + 1) -> {
                    result.append(commit.author.email)
                    index += 3
                }
                format.startsWith("at", index + 1) -> {
                    result.append(commit.author.whenSeconds)
                    index += 3
                }
                format.startsWith("ad", index + 1) -> {
                    result.append(authorDate())
                    index += 3
                }
                format.startsWith("ai", index + 1) -> {
                    result.append(
                        formatGitDate(
                            LogDateStyle.ISO,
                            commit.author.whenSeconds,
                            commit.author.tzOffsetMinutes,
                            nowEpochSeconds
                        )
                    )
                    index += 3
                }
                format.startsWith("aI", index + 1) -> {
                    result.append(
                        formatGitDate(
                            LogDateStyle.ISO_STRICT,
                            commit.author.whenSeconds,
                            commit.author.tzOffsetMinutes,
                            nowEpochSeconds
                        )
                    )
                    index += 3
                }
                format.startsWith("aD", index + 1) -> {
                    result.append(
                        formatGitDate(
                            LogDateStyle.RFC2822,
                            commit.author.whenSeconds,
                            commit.author.tzOffsetMinutes,
                            nowEpochSeconds
                        )
                    )
                    index += 3
                }
                format.startsWith("as", index + 1) -> {
                    result.append(
                        formatGitDate(
                            LogDateStyle.SHORT,
                            commit.author.whenSeconds,
                            commit.author.tzOffsetMinutes,
                            nowEpochSeconds
                        )
                    )
                    index += 3
                }
                format.startsWith("cn", index + 1) -> {
                    result.append(commit.committer.name)
                    index += 3
                }
                format.startsWith("ce", index + 1) -> {
                    result.append(commit.committer.email)
                    index += 3
                }
                format.startsWith("ct", index + 1) -> {
                    result.append(commit.committer.whenSeconds)
                    index += 3
                }
                format.startsWith("cd", index + 1) -> {
                    result.append(committerDate())
                    index += 3
                }
                format.startsWith("ci", index + 1) -> {
                    result.append(
                        formatGitDate(
                            LogDateStyle.ISO,
                            commit.committer.whenSeconds,
                            commit.committer.tzOffsetMinutes,
                            nowEpochSeconds
                        )
                    )
                    index += 3
                }
                format.startsWith("cI", index + 1) -> {
                    result.append(
                        formatGitDate(
                            LogDateStyle.ISO_STRICT,
                            commit.committer.whenSeconds,
                            commit.committer.tzOffsetMinutes,
                            nowEpochSeconds
                        )
                    )
                    index += 3
                }
                format.startsWith("cD", index + 1) -> {
                    result.append(
                        formatGitDate(
                            LogDateStyle.RFC2822,
                            commit.committer.whenSeconds,
                            commit.committer.tzOffsetMinutes,
                            nowEpochSeconds
                        )
                    )
                    index += 3
                }
                format.startsWith("cs", index + 1) -> {
                    result.append(
                        formatGitDate(
                            LogDateStyle.SHORT,
                            commit.committer.whenSeconds,
                            commit.committer.tzOffsetMinutes,
                            nowEpochSeconds
                        )
                    )
                    index += 3
                }
                else -> {
                    when (format[index + 1]) {
                        '%' -> result.append('%')
                        'n' -> result.append('\n')
                        'H' -> result.append(revCommit.id.name())
                        'h' -> result.append(abbreviate(repository, revCommit.id, 7))
                        's' -> result.append(displaySubject(commit.message))
                        'b' -> result.append(messageBody(commit.message))
                        'B' -> result.append(commit.message)
                        'T' -> result.append(commit.tree.name())
                        't' -> result.append(abbreviate(repository, commit.tree, 7))
                        'P' -> result.append(
                            commit.parents.joinToString(" ") { it.name() }
                        )
                        'p' -> result.append(
                            commit.parents.joinToString(" ") {
                                abbreviate(repository, it, 7)
                            }
                        )
                        'D' -> result.append(decorations.names(revCommit.id).joinToString(", "))
                        'd' -> {
                            val names = decorations.names(revCommit.id)
                            if (names.isNotEmpty()) {
                                result.append(" (").append(names.joinToString(", ")).append(')')
                            }
                        }
                        else -> result.append('%').append(format[index + 1])
                    }
                    index += 2
                }
            }
        }
        return result.toString()
    }

    private fun statusUpstreamRefExists(repository: Repository, upstream: String): Boolean {
        val database = repository.refDatabase
        fun exists(name: String): Boolean = try {
            database.resolve(name) != null
        } catch (_: Exception) {
            false
        }
        return if (upstream.startsWith("refs/")) {
            exists(upstream)
        } else {
            exists("refs/remotes/$upstream") || exists("refs/heads/$upstream")
        }
    }

    private fun porcelainBranchHeader(status: Status, repository: Repository): String {
        val branch = status.branch
        return when {
            branch.detached -> "HEAD (no branch)"
            !branch.hasCommits -> "No commits yet on ${branch.name ?: "HEAD"}"
            else -> buildString {
                append(branch.name ?: "HEAD")
                val upstream = branch.upstream ?: return@buildString
                append("...")
                append(upstream)
                when {
                    !statusUpstreamRefExists(repository, upstream) -> append(" [gone]")
                    branch.ahead != null && branch.behind != null -> {
                        val ahead = branch.ahead ?: 0
                        val behind = branch.behind ?: 0
                        when {
                            ahead > 0 && behind > 0 ->
                                append(" [ahead $ahead, behind $behind]")
                            ahead > 0 -> append(" [ahead $ahead]")
                            behind > 0 -> append(" [behind $behind]")
                        }
                    }
                }
            }
        }
    }

    private fun commitCountWord(count: Int): String =
        if (count == 1) "commit" else "commits"

    /**
     * Mirrors Git's detached HEAD description in `status`: the last checkout
     * reflog entry supplies both the detach point and its display name.
     */
    private fun detachedHeadDescription(
        repository: Repository,
        headId: ObjectId?
    ): String? {
        if (headId == null) return null
        val reflog = ReflogWriter(repository.gitDir, repository.config).read("HEAD")
            ?: return null
        val checkoutLine = reflog.lineSequence()
            .filter { it.isNotBlank() }
            .toList()
            .asReversed()
            .firstOrNull {
                it.substringAfter('\t', "").startsWith("checkout: moving from ")
            } ?: return null
        val message = checkoutLine.substringAfter('\t', "")
        val rest = message.removePrefix("checkout: moving from ")
        val marker = rest.indexOf(" to ")
        if (marker < 0) return null
        val target = rest.substring(marker + 4)
        if (target.isEmpty()) return null
        val detachedAt = checkoutLine.split(' ').getOrNull(1)
            ?.let(ObjectId::fromHexOrNull) ?: return null
        val described = describeDetachedTarget(repository, detachedAt, target)
        return if (detachedAt == headId) {
            "HEAD detached at $described"
        } else {
            "HEAD detached from $described"
        }
    }

    private fun describeDetachedTarget(
        repository: Repository,
        id: ObjectId,
        target: String
    ): String {
        val refs = repository.refDatabase
        val tagName = target.removePrefix("refs/tags/")
        if (tagName.isNotEmpty() &&
            tagName.none { it == '^' || it == '~' || it == '@' || it == ':' }
        ) {
            val tagId = refs.resolve("refs/tags/$tagName")
            if (tagId != null) {
                val peeled = try {
                    RevisionParser(repository).peelToCommit(tagId)
                } catch (_: Exception) {
                    null
                }
                if (peeled == id) return tagName
            }
        }
        val plain = target.isNotEmpty() &&
            target.none { it == '^' || it == '~' || it == '@' || it == ':' }
        val branchName = target.removePrefix("refs/heads/")
        if ((target.startsWith("refs/heads/") || plain) &&
            refs.resolve("refs/heads/$branchName") == id
        ) {
            return "refs/heads/$branchName"
        }
        if (target.startsWith("refs/") && refs.resolve(target) == id) {
            return target
        }
        if (plain) {
            for (candidate in listOf("refs/remotes/$target", "refs/$target")) {
                if (refs.resolve(candidate) == id) return target
            }
        }
        return abbreviate(repository, id, 7)
    }

    private fun writeStatusRecord(
        out: Output,
        prefix: ByteArray,
        path: ByteArray?,
        zeroTerminated: Boolean,
        quotePaths: Boolean,
        quoteSpaces: Boolean
    ) {
        if (zeroTerminated) {
            out.bytes(prefix)
            if (path != null) out.bytes(path)
            out.bytes(byteArrayOf(0))
        } else {
            out.bytes(prefix)
            if (path != null) {
                out.bytes(
                    if (quoteSpaces) {
                        quoteStatusPath(path, quotePaths)
                    } else {
                        quotePathBytes(path, quotePaths)
                    }
                )
            }
            out.line()
        }
    }

    /**
     * Renders a status path relative to the invocation directory, keeping the
     * trailing slash that marks a collapsed untracked directory.
     */
    private fun displayStatusPathBytes(pathBytes: ByteArray, prefixBytes: ByteArray): ByteArray {
        val directory = pathBytes.isNotEmpty() && pathBytes.last() == '/'.code.toByte()
        val base = if (directory) pathBytes.copyOfRange(0, pathBytes.size - 1) else pathBytes
        val display = displayPathBytes(base, prefixBytes)
        if (!directory) return display
        val builder = ByteArrayBuilder(display.size + 1)
        builder.write(display)
        builder.writeByte('/'.code)
        return builder.toByteArray()
    }

    /**
     * Quotes a status path the way Git's short/porcelain formats do: unusual
     * bytes according to `core.quotePath`, and spaces even when the byte-level
     * quoting option is disabled. `-z` output is written raw before reaching
     * this helper.
     */
    private fun quoteStatusPath(bytes: ByteArray, quoteHighBytes: Boolean): ByteArray {
        val quoted = GitPathQuote.quote(bytes, quoteHighBytes)
        if (quoted.size != bytes.size || bytes.none { it == ' '.code.toByte() }) {
            return quoted
        }
        val builder = ByteArrayBuilder(bytes.size + 2)
        builder.writeByte('"'.code)
        builder.write(bytes)
        builder.writeByte('"'.code)
        return builder.toByteArray()
    }

    private fun statusRawPathResolver(repository: Repository): (String) -> ByteArray {
        val rawPathBytes = HashMap<String, ByteArray>()
        fun rememberPath(path: String, bytes: ByteArray) {
            if (!rawPathBytes.containsKey(path)) rawPathBytes[path] = bytes.copyOf()
        }
        for (entry in repository.indexFile.read().entries) {
            rememberPath(entry.path, entry.pathBytes)
        }
        repository.headCommitId()?.let { head ->
            val raw = repository.objectDatabase.readRaw(head)
            if (raw.type == ObjectType.COMMIT) {
                val tree = Commit.parse(raw.data).tree
                for (item in TreeFlattener(repository.objectDatabase).flatten(tree)) {
                    rememberPath(item.path, item.pathBytes)
                }
            }
        }
        return { path -> rawPathBytes[path] ?: path.encodeToByteArray() }
    }

    private fun printLongStatus(
        out: Output,
        repository: Repository,
        status: Status,
        quotePaths: Boolean,
        prefixBytes: ByteArray = ByteArray(0),
        rawPath: (String) -> ByteArray = { it.encodeToByteArray() }
    ) {
        val branch = status.branch
        var trackingPrinted = false
        if (branch.detached) {
            val description = detachedHeadDescription(repository, branch.headId)
            if (description == null) {
                out.line("Not currently on any branch.")
            } else {
                out.line(description)
            }
        } else {
            out.line("On branch ${branch.name ?: "HEAD"}")
            if (branch.hasCommits) {
                val upstream = branch.upstream
                if (upstream != null) {
                    val gone = !statusUpstreamRefExists(repository, upstream)
                    val ahead = branch.ahead
                    val behind = branch.behind
                    when {
                        gone -> {
                            out.line(
                                "Your branch is based on '$upstream', but the upstream is gone."
                            )
                            trackingPrinted = true
                        }
                        ahead != null && behind != null -> {
                            when {
                                ahead == 0 && behind == 0 -> {
                                    out.line("Your branch is up to date with '$upstream'.")
                                    trackingPrinted = true
                                }
                                ahead > 0 && behind == 0 -> {
                                    out.line(
                                        "Your branch is ahead of '$upstream' by $ahead " +
                                            "${commitCountWord(ahead)}."
                                    )
                                    out.line(
                                        "  (use \"kgit push\" to publish your local commits)"
                                    )
                                    trackingPrinted = true
                                }
                                ahead == 0 && behind > 0 -> {
                                    out.line(
                                        "Your branch is behind '$upstream' by $behind " +
                                            "${commitCountWord(behind)}, and can be " +
                                            "fast-forwarded."
                                    )
                                    out.line(
                                        "  (use \"kgit merge $upstream\" to update your local branch)"
                                    )
                                    trackingPrinted = true
                                }
                                else -> {
                                    out.line(
                                        "Your branch and '$upstream' have diverged,"
                                    )
                                    out.line(
                                        "and have $ahead and $behind different commits " +
                                            "each, respectively."
                                    )
                                    out.line(
                                        "  (use \"kgit merge $upstream\" if you want to integrate the " +
                                            "remote branch with yours)"
                                    )
                                    trackingPrinted = true
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!branch.hasCommits) {
            out.line()
            out.line("No commits yet")
        }
        if (trackingPrinted) out.line()

        val unmerged = status.changed.filter { it.isUnmerged }
        val staged = status.changed.filter { !it.isUnmerged && it.indexStatus != ' ' }
        val unstaged = status.changed.filter { !it.isUnmerged && it.workTreeStatus != ' ' }
        var printedSection = false
        var firstContent = true

        val mergeInProgress = repository.gitDir.isFile("MERGE_HEAD")
        val mergePending = mergeInProgress && unmerged.isEmpty()
        if (unmerged.isNotEmpty()) {
            out.line("You have unmerged paths.")
            out.line("  (fix conflicts and run \"kgit commit\")")
            out.line("  (use \"kgit merge --abort\" to abort the merge)")
        } else if (mergePending) {
            out.line("All conflicts fixed but you are still merging.")
            out.line("  (use \"kgit commit\" to conclude merge)")
        }

        fun line(entry: StatusEntry, label: String?, includeOldPath: Boolean = false) {
            if (label != null) out.text("\t$label")
            else out.text("\t")
            val oldPath = if (includeOldPath) entry.oldPath else null
            if (oldPath != null) {
                out.bytes(
                    quotePathBytes(
                        displayStatusPathBytes(rawPath(oldPath), prefixBytes),
                        quotePaths
                    )
                )
                out.text(" -> ")
            }
            out.bytes(
                quotePathBytes(
                    displayStatusPathBytes(rawPath(entry.path), prefixBytes),
                    quotePaths
                )
            )
            out.line()
        }

        fun section(
            title: String,
            entries: List<StatusEntry>,
            hints: List<String>,
            includeOldPath: Boolean,
            label: (StatusEntry) -> String
        ) {
            if (entries.isEmpty()) return
            if (!firstContent || !branch.hasCommits) out.line()
            firstContent = false
            out.line(title)
            for (hint in hints) out.line(hint)
            for (entry in entries) line(entry, label(entry), includeOldPath)
            printedSection = true
        }

        section(
            "Changes to be committed:",
            staged,
            listOf("  (use \"kgit reset HEAD -- <file>...\" to unstage)"),
            includeOldPath = true
        ) { stagedLabel(it.indexStatus) }
        section(
            "Changes not staged for commit:",
            unstaged,
            listOf(
                "  (use \"kgit add <file>...\" to update what will be committed)",
                "  (use \"kgit checkout -- <file>...\" to discard changes in working directory)"
            ),
            includeOldPath = false
        ) { unstagedLabel(it.workTreeStatus) }
        if (unmerged.isNotEmpty()) {
            if (!firstContent || !branch.hasCommits) out.line()
            firstContent = false
            out.line("Unmerged paths:")
            val hint = if (unmerged.any { 'D' in it.code }) {
                "  (use \"kgit add/rm <file>...\" as appropriate to mark resolution)"
            } else {
                "  (use \"kgit add <file>...\" to mark resolution)"
            }
            out.line(hint)
            for (entry in unmerged) {
                out.text("\t${unmergedLabel(entry).padEnd(17)}")
                out.bytes(
                    quotePathBytes(
                        displayStatusPathBytes(entry.pathBytes, prefixBytes),
                        quotePaths
                    )
                )
                out.line()
            }
            printedSection = true
        }
        if (status.untracked.isNotEmpty()) {
            if (!firstContent || !branch.hasCommits) out.line()
            firstContent = false
            out.line("Untracked files:")
            out.line("  (use \"kgit add <file>...\" to include in what will be committed)")
            for (entry in status.untracked) line(entry, null)
            printedSection = true
        }
        if (status.ignored.isNotEmpty()) {
            if (!firstContent || !branch.hasCommits) out.line()
            firstContent = false
            out.line("Ignored files:")
            out.line("  (use \"kgit add -f <file>...\" to include in what will be committed)")
            for (entry in status.ignored) line(entry, null)
            printedSection = true
        }

        if (printedSection) out.line()
        if (!printedSection) {
            if (!mergePending) {
                if (!branch.hasCommits) out.line()
                if (branch.hasCommits) {
                    out.line("nothing to commit, working tree clean")
                } else {
                    out.line(
                        "nothing to commit (create/copy files and use \"kgit add\" to track)"
                    )
                }
            }
        } else if (!mergePending && staged.isEmpty() && branch.hasCommits) {
            if (unstaged.isNotEmpty()) {
                out.line("no changes added to commit (use \"kgit add\" and/or \"kgit commit -a\")")
            } else if (status.untracked.isNotEmpty()) {
                out.line("nothing added to commit but untracked files present (use \"kgit add\" to track)")
            }
        }
    }

    private fun stagedLabel(code: Char): String = when (code) {
        'A' -> "new file:   "
        'M' -> "modified:   "
        'D' -> "deleted:    "
        'R' -> "renamed:    "
        'C' -> "copied:     "
        'T' -> "typechange: "
        else -> "unmerged:   "
    }

    private fun unstagedLabel(code: Char): String = when (code) {
        'A' -> "new file:   "
        'M' -> "modified:   "
        'D' -> "deleted:    "
        'R' -> "renamed:    "
        'C' -> "copied:     "
        'T' -> "typechange: "
        else -> "unmerged:   "
    }

    private fun unmergedLabel(entry: StatusEntry): String = when (entry.code) {
        "UU" -> "both modified:"
        "AA" -> "both added:"
        "UD" -> "deleted by them:"
        "DU" -> "deleted by us:"
        "AU" -> "added by us:"
        "UA" -> "added by them:"
        "DD" -> "both deleted:"
        else -> "unmerged:"
    }

    private fun dereference(database: RefDatabase, name: String): String {
        var current = name
        var symbolicHops = 0
        while (symbolicHops <= RefDatabase.MAX_SYMBOLIC_DEPTH) {
            val ref = database.get(current) ?: return current
            if (ref !is SymbolicRef) return current
            current = ref.target
            symbolicHops++
        }
        throw CliFailure("symbolic ref chain is too deep at $current")
    }

    private fun resolveExpected(parser: RevisionParser, value: String): ObjectId =
        if (isZeroId(value)) ObjectId.ZERO else parser.resolve(value)

    private fun isZeroId(value: String): Boolean =
        value.length == ObjectId.HEX_CHARS && value.all { it == '0' }

    private fun abbreviate(repository: Repository, id: ObjectId, length: Int): String {
        if (length >= ObjectId.HEX_CHARS) return id.name()
        var current = maxOf(length, 4)
        while (current < ObjectId.HEX_CHARS) {
            val prefix = id.name().substring(0, current)
            val matches = repository.objectDatabase.resolveAbbrev(prefix)
            if (matches.size <= 1) return prefix
            current++
        }
        return id.name()
    }

    private fun abbreviateId(id: ObjectId, length: Int): String =
        id.name().substring(0, minOf(length, ObjectId.HEX_CHARS))

    private fun shortenRef(name: String): String = when {
        name.startsWith("refs/heads/") -> name.removePrefix("refs/heads/")
        name.startsWith("refs/tags/") -> name.removePrefix("refs/tags/")
        name.startsWith("refs/remotes/") -> name.removePrefix("refs/remotes/")
        name == "HEAD" -> "HEAD"
        else -> name
    }

    private fun quotePathBytes(bytes: ByteArray, quoteHighBytes: Boolean): ByteArray =
        GitPathQuote.quote(bytes, quoteHighBytes)

    /**
     * Applies Git's `core.logAllRefUpdates` rules to an update.
     *
     * `true` (the default in a working repository) logs HEAD and the standard
     * ref namespaces; `always` logs every ref, and `false` disables new entries.
     * Deleting a ref removes its reflog regardless of this setting.
     */
    private fun reflogEnabled(repository: Repository, refName: String): Boolean =
        ReflogWriter(repository.gitDir, repository.config).shouldLog(refName)

    /**
     * Git's `show-ref` pattern rule: a pattern matches a ref when it is the
     * full ref name or a slash-delimited suffix of it. It is not a glob, so
     * patterns containing `*` or `?` match nothing.
     */
    private fun matchesPattern(name: String, pattern: String): Boolean =
        name == pattern || name.endsWith("/$pattern")

    private fun openRepository(
        host: CliHost,
        workDir: String,
        gitDirOption: String?
    ): Repository = host.openRepository(workDir, gitDirOption)

    /**
     * Opens a repository for a command that reads or writes the working tree.
     *
     * Git refuses these commands when the current directory is inside the Git
     * directory (`cd .git && git status`), even though the repository has a
     * work tree, and for bare repositories. Both cases use the same message.
     */
    private fun openWorkTreeRepository(
        host: CliHost,
        workDir: String,
        gitDirOption: String?
    ): Repository {
        val repository = openRepository(host, workDir, gitDirOption)
        if (host.workTreePath(repository) == null) {
            throw CliFailure("this operation must be run in a work tree")
        }
        if (host.pathStartsWith(workDir, host.gitDirPath(repository))) {
            throw CliFailure("this operation must be run in a work tree")
        }
        return repository
    }

    private fun resolvePath(host: CliHost, base: String, value: String): String =
        host.resolvePath(base, value)

    private fun resolveDotGit(host: CliHost, workTree: String): String {
        val dotGit = host.resolvePath(workTree, ".git")
        if (host.isRegularFile(dotGit)) {
            val text = try {
                host.readText(dotGit)
            } catch (_: Exception) {
                return dotGit
            }
            val line = text.lineSequence().firstOrNull()?.trim() ?: return dotGit
            if (line.startsWith("gitdir:")) {
                val value = line.substringAfter("gitdir:").trim()
                if (value.isNotEmpty()) {
                    return if (host.isAbsolutePath(value)) {
                        host.normalizePath(value)
                    } else {
                        host.resolvePath(workTree, value)
                    }
                }
            }
        }
        return dotGit
    }

    /**
     * Git calls an existing directory a reinitialization when it already has a
     * `HEAD` file, even if `objects`/`refs` are missing (init creates them).
     * Requiring the full layout would print "Initialized empty" for a partial
     * `.git` directory that Git calls "Reinitialized existing".
     */
    private fun looksLikeGitDir(host: CliHost, path: String): Boolean =
        host.isRegularFile(host.resolvePath(path, "HEAD"))

    private fun displayPath(path: String): String {
        val text = path.replace('\\', '/')
        return if (text.endsWith("/")) text else "$text/"
    }

    /**
     * Renders a Git-dir-relative path (such as `objects/pack/pack-x.pack`)
     * relative to the invocation directory. From the worktree root this yields
     * `.git/objects/pack/pack-x.pack`, which is the path the user can inspect.
     */
    private fun displayPackPath(
        host: CliHost,
        workDir: String,
        repository: Repository,
        packPath: String
    ): String {
        val absolute = host.resolvePath(host.gitDirPath(repository), packPath)
        return try {
            host.relativePath(workDir, absolute).replace('\\', '/')
        } catch (_: IllegalArgumentException) {
            absolute.replace('\\', '/')
        }
    }

    private fun parseObjectType(value: String): ObjectType =
        try {
            ObjectType.fromString(value.lowercase())
        } catch (_: IllegalArgumentException) {
            throw CliFailure("invalid object type: $value")
        }

    private class Output(private val sink: CliOutput) {
        fun bytes(data: ByteArray) {
            sink.writeBytes(data)
        }

        fun text(value: String) {
            sink.writeText(value)
        }

        fun line(value: String = "") {
            sink.writeLine(value)
        }

        fun flush() {
            sink.flush()
        }
    }

    private class CliFailure(
        message: String,
        val exitCode: Int = 128,
        val prefix: String = "fatal"
    ) : RuntimeException(message)

    /** Thrown when a command parses `-h`/`--help`; caught in [dispatch]. */
    private class HelpRequested(val command: String) : RuntimeException()

    private enum class ConfigAction {
        AUTO,
        GET,
        GET_ALL,
        GET_REGEXP,
        SET,
        ADD,
        UNSET,
        UNSET_ALL,
        LIST,
        RENAME_SECTION,
        REMOVE_SECTION
    }

    private enum class ConfigScope {
        ANY,
        LOCAL,
        WORKTREE,
        GLOBAL,
        SYSTEM,
        FILE
    }

    private enum class ConfigType {
        BOOL,
        INT,
        PATH
    }

    private data class ConfigKey(
        val section: String,
        val subsection: String?,
        val key: String
    )

    private data class ConfigSection(val name: String, val subsection: String?)

    /**
     * One configuration file and the values loaded from it. [displayPath] is
     * the path Git-style `--show-origin` prints; [exists] records whether the
     * file was present before any write, so reads and `--list` can distinguish
     * an absent file from an empty one.
     */
    private class ConfigLayer(
        val scope: String,
        val displayPath: String,
        val store: FileStore,
        val fileName: String,
        val exists: Boolean,
        val config: GitConfig,
        val commandLine: Boolean = false,
        val saveFailure: CliFailure? = null
    ) {
        fun save() {
            saveFailure?.let { throw it }
            config.save(store, fileName)
        }
    }

    private data class CommandSpec(
        val group: String,
        val description: String,
        val usage: String
    )

    private const val TOP_LEVEL_USAGE =
        "usage: kgit [-C <path>] [--git-dir <path>] <command> [<args>]"

    private const val HELP_USAGE = "usage: kgit help [<command>]"

    private const val DEFAULT_INITIAL_BRANCH = "main"

    private const val MAX_LS_TREE_DEPTH = 4096

    private val LS_TREE_FORMAT_FIELDS = setOf(
        "objectmode",
        "objecttype",
        "objectname",
        "objectsize",
        "objectsize:padded",
        "path"
    )

    private val PRETTY_PRESETS = setOf(
        "short", "medium", "full", "fuller", "email", "raw", "reference"
    )

    private const val CAT_FILE_DEFAULT_BATCH_FORMAT =
        "%(objectname) %(objecttype) %(objectsize)"
    private val CAT_FILE_FLUSH_COMMAND = "flush".encodeToByteArray()
    private val CAT_FILE_INFO_COMMAND = "info".encodeToByteArray()
    private val CAT_FILE_CONTENTS_COMMAND = "contents".encodeToByteArray()
    private val CAT_FILE_INFO_PREFIX = "info ".encodeToByteArray()
    private val CAT_FILE_CONTENTS_PREFIX = "contents ".encodeToByteArray()
    private val CAT_FILE_FLUSH_PREFIX = "flush ".encodeToByteArray()
    private val EMPTY_BYTES = ByteArray(0)

    private const val HEX_UPPER = "0123456789ABCDEF"

    private val WEEKDAY_NAMES =
        arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")

    private val MONTH_NAMES =
        arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun",
            "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    private const val NO_DIRECTORY_NAME_GUESSED =
        "No directory name could be guessed.\n" +
            "Please specify a directory on the command line"

    // Commands are ordered by help group. Keeping usage text here prevents the
    // parser, help output and error messages from drifting apart.
    private val COMMANDS: Map<String, CommandSpec> = linkedMapOf(
        "init" to CommandSpec(
            "Repository",
            "Create an empty kGit repository",
            "usage: kgit init [-q|--quiet] [--bare] " +
                "[-b <branch>|--initial-branch=<branch>] [<directory>]"
        ),
        "config" to CommandSpec(
            "Repository",
            "Get and set configuration variables",
            "usage: kgit config [<scope>] [<type>] <key> [<value>]\n" +
                "   or: kgit config [<scope>] [<type>] --get|--get-all <key>\n" +
                "   or: kgit config [<scope>] --get-regexp <regexp>\n" +
                "   or: kgit config [<scope>] --add <key> <value>\n" +
                "   or: kgit config [<scope>] --unset|--unset-all <key>\n" +
                "   or: kgit config [<scope>] (-l|--list) [--name-only]\n" +
                "   or: kgit config [<scope>] --rename-section <old> <new>\n" +
                "   or: kgit config [<scope>] --remove-section <section>"
        ),
        "hash-object" to CommandSpec(
            "Object inspection",
            "Compute object IDs and optionally store objects",
            "usage: kgit hash-object [-t <type>] [-w] [--stdin] [--stdin-paths] " +
                "[--path=<file>] [--filters|--no-filters] [--literally] " +
                "[--] [<file>...]"
        ),
        "cat-file" to CommandSpec(
            "Object inspection",
            "Show the type, size or contents of an object",
            "usage: kgit cat-file (-t|-s|-p|-e) <object>\n" +
                "   or: kgit cat-file <type> <object>\n" +
                "   or: kgit cat-file (--batch|--batch-check|--batch-command) " +
                "[--batch-all-objects] [-Z] [--buffer] [<format>]"
        ),
        "ls-tree" to CommandSpec(
            "Object inspection",
            "List the contents of a tree object",
            "usage: kgit ls-tree [-d] [-r] [-t] [-l|--long] [-z] " +
                "[--name-only|--name-status] [--object-only] " +
                "[--full-name|--full-tree] [--abbrev[=<n>]] [--format=<format>] " +
                "<tree-ish> [<path>...]"
        ),
        "rev-parse" to CommandSpec(
            "Object inspection",
            "Resolve revisions and inspect repository paths",
            "usage: kgit rev-parse [--verify] [-q|--quiet] [--short[=<n>]] " +
                "[--git-dir] [--absolute-git-dir] [--git-common-dir] " +
                "[--show-toplevel] [--show-prefix] [--show-cdup] " +
                "[--is-inside-work-tree] [--is-inside-git-dir] " +
                "[--is-bare-repository] [--is-shallow-repository] " +
                "[--abbrev-ref] [--] <args>"
        ),
        "update-ref" to CommandSpec(
            "Object inspection",
            "Create, update or delete a ref",
            "usage: kgit update-ref [-d] [--no-deref] [-m <reason>] [--] " +
                "<ref> [<newvalue> [<oldvalue>]]\n" +
                "   or: kgit update-ref --stdin [-z]"
        ),
        "symbolic-ref" to CommandSpec(
            "Object inspection",
            "Read, write or delete a symbolic ref",
            "usage: kgit symbolic-ref [--short] [-d|--delete] [--] <name> [<target>]"
        ),
        "show-ref" to CommandSpec(
            "Object inspection",
            "List refs and their object IDs",
            "usage: kgit show-ref [--head] [--heads|--branches] [--tags] [--verify] " +
                "[-d|--dereference] [--exists] [-q|--quiet] [--hash[=<n>]|-s] " +
                "[--] [<ref>...]"
        ),
        "write-tree" to CommandSpec(
            "Object inspection",
            "Create a tree object from the current index",
            "usage: kgit write-tree"
        ),
        "commit-tree" to CommandSpec(
            "Object inspection",
            "Create a commit object from a tree",
            "usage: kgit commit-tree <tree> [-p <parent>]... [-m <message>]... " +
                "[-F <file>]"
        ),
        "add" to CommandSpec(
            "Working tree",
            "Add file contents to the index",
            "usage: kgit add [-A|--all] [-u|--update] [-f|--force] " +
                "[-N|--intent-to-add] [--] <pathspec>..."
        ),
        "rm" to CommandSpec(
            "Working tree",
            "Remove files from the working tree and the index",
            "usage: kgit rm [-r|--recursive] [--cached] [-f|--force] [--] " +
                "<pathspec>..."
        ),
        "ls-files" to CommandSpec(
            "Working tree",
            "Show index and working-tree paths",
            "usage: kgit ls-files [-s|--stage] [-c|--cached] [-o|--others] " +
                "[-d|--deleted] [-m|--modified] [--exclude-standard] [-z] [--] " +
                "[<pathspec>...]"
        ),
        "status" to CommandSpec(
            "Working tree",
            "Show the working tree status",
            "usage: kgit status [--porcelain[=v1|v2]] [-s|--short] [--long] [-z] " +
                "[-b|--branch] " +
                "[-u|--untracked-files[=no|normal|all]] " +
                "[--ignored[=no|traditional|matching]] [--] [<pathspec>...]"
        ),
        "commit" to CommandSpec(
            "Commit history",
            "Record staged changes as a commit",
            "usage: kgit commit [-a|--all] [--allow-empty] [--amend] [--no-edit] " +
                "[-q|--quiet] [--reset-author] [-m <message>]... [-F <file>] " +
                "[--author=<author>]"
        ),
        "log" to CommandSpec(
            "Commit history",
            "Show commit history",
            "usage: kgit log [--oneline] [-n <n>|--max-count=<n>] [--first-parent] " +
                "[--author-date-order] [--graph] [--format=<fmt>|--pretty=<fmt>] " +
                "[--date=<fmt>] [--all] " +
                "[-p|--patch|--stat|--name-only|--name-status] [--] " +
                "[<rev>...|A..B|^A|<rev>^@|<rev>^!]"
        ),
        "rev-list" to CommandSpec(
            "Commit history",
            "List commit objects in reverse chronological order",
            "usage: kgit rev-list [--count] [-n <n>|--max-count=<n>] [--reverse] " +
                "[--topo-order|--date-order|--author-date-order] [--first-parent] [--parents] " +
                "[--objects|--objects-edge] [--boundary] [--no-merges|--merges] " +
                "[--abbrev-commit[=<n>]|--no-abbrev-commit] " +
                "[--all|--branches|--tags|--remotes] [--not] " +
                "[<rev>...|A..B|A...B|^A] [--] [<pathspec>...]"
        ),
        "diff" to CommandSpec(
            "Commit history",
            "Show changes between commits, the index and the working tree",
            "usage: kgit diff [--cached|--staged] [--stat] [--name-only] " +
                "[--name-status] [--exit-code] [--quiet] [-U<n>] " +
                "[-M[<n>]|--no-renames] [--no-color] [<commit>] " +
                "[<commit2>|A..B] [--] [<pathspec>...]"
        ),
        "show" to CommandSpec(
            "Commit history",
            "Show a commit and its changes",
            "usage: kgit show [--stat] [--name-only] [--name-status] [-p|--patch] " +
                "[-U<n>] [--format=<fmt>|--pretty=<fmt>] [--date=<fmt>] " +
                "[<rev>] [--] [<pathspec>...]"
        ),
        "branch" to CommandSpec(
            "Branches & merging",
            "List, create or delete branches",
            "usage: kgit branch [-a|--all] [-r|--remotes] [-v|--verbose] " +
                "[-q|--quiet] [-f|--force] [--list [<pattern>]] " +
                "[<name> [<start-point>]]\n" +
                "   or: kgit branch (-d|-D) <name>..."
        ),
        "checkout" to CommandSpec(
            "Branches & merging",
            "Switch branches or restore working-tree files",
            "usage: kgit checkout [-b <new>] [-B <new>] [-f|--force] [--detach] " +
                "[-q|--quiet] <branch|commit>\n" +
                "   or: kgit checkout [-f|--force] [" +
                "--ours|-2|--theirs|-3] [<tree-ish>] -- <pathspec>..."
        ),
        "switch" to CommandSpec(
            "Branches & merging",
            "Switch branches",
            "usage: kgit switch [-c|--create <new>] [-C <new>] [-f|--force] " +
                "[--detach] [-q|--quiet] <branch|commit>"
        ),
        "reset" to CommandSpec(
            "Branches & merging",
            "Reset HEAD, the index or the working tree",
            "usage: kgit reset [--soft|--mixed|--hard] [-q|--quiet] [<commit>]\n" +
                "   or: kgit reset [<tree-ish>] -- <pathspec>..."
        ),
        "merge" to CommandSpec(
            "Branches & merging",
            "Join another branch into the current branch",
            "usage: kgit merge [--ff|--no-ff|--ff-only] [--squash] " +
                "[--no-edit] [-m <message>] [--into-name <name>] [--no-commit] " +
                "<commit>...\n" +
                "   or: kgit merge --abort|--quit|--continue"
        ),
        "tag" to CommandSpec(
            "Branches & merging",
            "Create, list or delete tags",
            "usage: kgit tag [-a|--annotate] [-m <message>] [-F <file>] [-f|--force] " +
                "<name> [<rev>]\n" +
                "   or: kgit tag -d <name>...\n" +
                "   or: kgit tag [-l [<pattern>]]"
        ),
        "reflog" to CommandSpec(
            "Maintenance",
            "Show, expire or delete reflog entries",
            "usage: kgit reflog [show] [--oneline] [-n <n>] [--format=<fmt>] " +
                "[--] [<ref>]\n" +
                "   or: kgit reflog delete [-n|--dry-run] [--updateref] <ref>@{<n>}...\n" +
                "   or: kgit reflog expire [--expire=<time>] " +
                "[--expire-unreachable=<time>] [--updateref]\n" +
                "                         [--dry-run] [--verbose] [--all [<ref>...]]"
        ),
        "gc" to CommandSpec(
            "Maintenance",
            "Pack reachable objects; unreachable objects are always retained",
            "usage: kgit gc [--aggressive] [-q|--quiet]"
        ),
        "count-objects" to CommandSpec(
            "Maintenance",
            "Show object database statistics",
            "usage: kgit count-objects [-v|--verbose] [-H]"
        ),
        "verify-pack" to CommandSpec(
            "Maintenance",
            "Verify a pack index and its pack file",
            "usage: kgit verify-pack [-v|--verbose] [-s|--stat-only] <idx>..."
        ),
        "clone" to CommandSpec(
            "Clone",
            "Clone a repository from a local path",
            "usage: kgit clone [--bare] [-q|--quiet] [-b <branch>] " +
                "[--no-checkout] <source> [<directory>]"
        ),
        "worktree" to CommandSpec(
            "Worktree",
            "Manage multiple working trees",
            "usage: kgit worktree add [<options>] <path> [<commit-ish>]\n" +
                "   or: kgit worktree list [--porcelain] [-v|--verbose]\n" +
                "   or: kgit worktree remove [-f] <path>\n" +
                "   or: kgit worktree move [-f -f] <path> <new-path>\n" +
                "   or: kgit worktree repair [<path>...]\n" +
                "   or: kgit worktree prune [-n|--dry-run] [-v|--verbose] " +
                "[--expire <time>]\n" +
                "   or: kgit worktree lock [--reason=<string>] <path>\n" +
                "   or: kgit worktree unlock <path>"
        ),
        "fetch" to CommandSpec(
            "Remote",
            "Download objects and refs from a local repository",
            "usage: kgit fetch [-q] [--dry-run] [-p|--prune] [-t|--tags] " +
                "[--no-tags] [--all] [-f|--force] [<remote>] [<refspec>...]"
        ),
        "push" to CommandSpec(
            "Remote",
            "Update remote refs along with associated objects",
            "usage: kgit push [-q] [-n|--dry-run] [-f|--force] [--all] [--tags] " +
                "[-d|--delete] [-u|--set-upstream] [<remote>] [<refspec>...]"
        ),
        "fsck" to CommandSpec(
            "Repository",
            "Verify the connectivity and validity of objects and refs",
            "usage: kgit fsck [--root] [--tags] [--unreachable] " +
                "[--[no-]dangling] [--[no-]reflogs] [--lost-found] [--strict] " +
                "[--connectivity-only] [<object>...]"
        ),
        "describe" to CommandSpec(
            "Refs",
            "Describe a commit using the most recent reachable tag",
            "usage: kgit describe [--tags] [--all] [--long] [--always] " +
                "[--abbrev=<n>] [--match=<pattern>] [--exclude=<pattern>] " +
                "[--first-parent] [--exact-match] [--dirty[=<mark>]] [<commit>...]"
        ),
        "clean" to CommandSpec(
            "Worktree",
            "Remove untracked files from the working tree",
            "usage: kgit clean [-d] [-f] [-n] [-q] [-x|-X] [-e <pattern>] " +
                "[--] [<pathspec>...]"
        ),
        "for-each-ref" to CommandSpec(
            "Refs",
            "List references with formatted fields",
            "usage: kgit for-each-ref [--format=<format>] [--sort=<key>] " +
                "[--count=<n>] [--shell] [<pattern>...]"
        ),
        "remote" to CommandSpec(
            "Repository",
            "Manage the set of tracked repositories",
            "usage: kgit remote [-v|--verbose]\n" +
                "   or: kgit remote add <name> <url>\n" +
                "   or: kgit remote remove <name>\n" +
                "   or: kgit remote rename <old> <new>\n" +
                "   or: kgit remote get-url [--push] <name>\n" +
                "   or: kgit remote set-url [--push] <name> <url>\n" +
                "   or: kgit remote prune [-n|--dry-run] <name>...\n" +
                "   or: kgit remote set-head <name> (-a|--auto|-d|--delete|<branch>)\n" +
                "   or: kgit remote set-branches [--add] <name> [<branch>...]"
        )
    )

    private fun commandUsage(command: String): String =
        if (command == "help") HELP_USAGE else COMMANDS[command]?.usage ?: TOP_LEVEL_USAGE

    private fun usageFailure(command: String, exitCode: Int = 128): Nothing =
        throw CliFailure(commandUsage(command), exitCode = exitCode, prefix = "")

    private fun unknownOption(command: String, option: String): Nothing =
        throw CliFailure(
            "unknown option: $option\n${commandUsage(command)}",
            exitCode = 129,
            prefix = "error"
        )

    private fun unknownGlobalOption(option: String): CliFailure =
        CliFailure(
            "unknown option: $option\n$TOP_LEVEL_USAGE",
            exitCode = 129,
            prefix = "error"
        )

    private fun topLevelHelp(): String = buildString {
        appendLine(TOP_LEVEL_USAGE)
        appendLine()
        appendLine("These are common kGit commands in various situations:")
        var currentGroup: String? = null
        for ((name, spec) in COMMANDS) {
            if (spec.group != currentGroup) {
                currentGroup = spec.group
                appendLine()
                appendLine(spec.group)
            }
            append("   ")
            append(name.padEnd(15))
            appendLine(spec.description)
        }
        appendLine()
        appendLine("Options:")
        appendLine("  -C <path>          Run as if started in <path>")
        appendLine("  -c <name>=<value>  Pass a configuration parameter to the command")
        appendLine("  --git-dir <path>   Use <path> as the Git directory")
        appendLine("  --bare             Treat the repository as a bare repository")
        appendLine("  --no-pager         Do not pipe output into a pager")
        appendLine("  -v, --version      Show the kGit version")
        appendLine("  -h, --help         Show this help")
        appendLine("  help [<command>]   Show help for a command")
    }
}

/** Runs the common CLI against [host]. */
/** Detail level of the `show` header for an annotated tag. */
private enum class ShowTagStyle {
    DEFAULT,
    FORMAT,
    ONELINE
}

/** Path spelling used by the `status` output formats. */
private enum class StatusFormat {
    LONG,
    SHORT,
    PORCELAIN,
    PORCELAIN_V2
}

fun runCli(args: List<String>, host: CliHost): Int = Cli.execute(args, host)
