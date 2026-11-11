package org.kgit.cli

import org.kgit.core.ObjectId
import org.kgit.core.ObjectType
import org.kgit.core.errors.AmbiguousObjectException
import org.kgit.core.errors.NoSuchFileException
import org.kgit.core.errors.NoSuchObjectException
import org.kgit.core.errors.RefUpdateException
import org.kgit.core.errors.RepositoryNotFoundException
import org.kgit.core.fs.NioFileStore
import org.kgit.core.objects.FileMode
import org.kgit.core.objects.GitObjectCodec
import org.kgit.core.objects.Tree
import org.kgit.core.repo.DirectRef
import org.kgit.core.repo.GitConfig
import org.kgit.core.repo.JvmRepository
import org.kgit.core.repo.Ref
import org.kgit.core.repo.RefDatabase
import org.kgit.core.repo.Repository
import org.kgit.core.repo.SymbolicRef
import org.kgit.core.util.ByteArrayBuilder
import org.kgit.core.worktree.IgnoreRules
import org.kgit.core.worktree.IndexOperations
import org.kgit.core.worktree.WorkingTree
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path

/** Version reported by `kgit --version`. */
const val KGIT_VERSION: String = "0.1.0"

/**
 * Command-line entry point. Commands write to the supplied streams so tests can
 * exercise them without spawning a process. Blobs are written as raw bytes; text
 * is never used for binary payloads.
 */
object Cli {
    @JvmStatic
    fun execute(
        args: List<String>,
        cwd: Path,
        stdout: OutputStream,
        stderr: OutputStream,
        stdin: InputStream = System.`in`
    ): Int {
        val out = Output(stdout)
        val err = Output(stderr)
        return try {
            dispatch(args, cwd.toAbsolutePath().normalize(), out, err, stdin)
        } catch (failure: CliFailure) {
            if (!failure.message.isNullOrEmpty()) err.line("${failure.prefix}: ${failure.message}")
            failure.exitCode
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
        } catch (exception: IllegalArgumentException) {
            err.line("fatal: ${exception.message ?: "invalid argument"}")
            128
        } catch (exception: IllegalStateException) {
            err.line("fatal: ${exception.message ?: "invalid repository state"}")
            128
        } catch (exception: IOException) {
            err.line("fatal: ${exception.message ?: "I/O error"}")
            128
        } catch (exception: Exception) {
            err.line("fatal: ${exception.message ?: exception::class.simpleName ?: "error"}")
            128
        } finally {
            try {
                stdout.flush()
            } catch (_: IOException) {
                // Nothing useful can be reported if stdout is gone.
            }
            try {
                stderr.flush()
            } catch (_: IOException) {
                // Nothing useful can be reported if stderr is gone.
            }
        }
    }

    private fun dispatch(
        args: List<String>,
        initialCwd: Path,
        out: Output,
        err: Output,
        stdin: InputStream
    ): Int {
        var workDir = initialCwd
        var gitDirOption: Path? = null
        var index = 0

        while (index < args.size) {
            val argument = args[index]
            when {
                argument == "-C" -> {
                    val value = args.getOrNull(index + 1)
                        ?: throw CliFailure("option -C requires a path")
                    workDir = resolvePath(workDir, value)
                    index += 2
                }
                argument.startsWith("-C") && argument.length > 2 -> {
                    workDir = resolvePath(workDir, argument.substring(2))
                    index++
                }
                argument == "--git-dir" -> {
                    val value = args.getOrNull(index + 1)
                        ?: throw CliFailure("option --git-dir requires a path")
                    gitDirOption = resolvePath(workDir, value)
                    index += 2
                }
                argument.startsWith("--git-dir=") -> {
                    gitDirOption = resolvePath(workDir, argument.substringAfter('='))
                    index++
                }
                argument == "-h" || argument == "--help" -> {
                    out.text(HELP)
                    return 0
                }
                argument == "--version" -> {
                    out.line("kgit version $KGIT_VERSION")
                    return 0
                }
                argument.startsWith("-") -> throw CliFailure("unknown option: $argument")
                else -> break
            }
        }

        if (index >= args.size) {
            err.line("usage: kgit [-C <path>] [--git-dir <path>] <command> [<args>]")
            return 128
        }

        val command = args[index]
        val rest = args.subList(index + 1, args.size)
        return when (command) {
            "init" -> commandInit(rest, workDir, gitDirOption, out)
            "hash-object" -> commandHashObject(rest, workDir, gitDirOption, out, stdin)
            "cat-file" -> commandCatFile(rest, workDir, gitDirOption, out)
            "rev-parse" -> commandRevParse(rest, workDir, gitDirOption, out, err)
            "update-ref" -> commandUpdateRef(rest, workDir, gitDirOption)
            "symbolic-ref" -> commandSymbolicRef(rest, workDir, gitDirOption, out)
            "show-ref" -> commandShowRef(rest, workDir, gitDirOption, out, err)
            "add" -> commandAdd(rest, workDir, gitDirOption)
            "rm" -> commandRemove(rest, workDir, gitDirOption)
            "ls-files" -> commandLsFiles(rest, workDir, gitDirOption, out)
            "help" -> {
                out.text(HELP)
                0
            }
            else -> throw CliFailure("unknown command: $command")
        }
    }

    private fun commandInit(
        args: List<String>,
        workDir: Path,
        gitDirOption: Path?,
        out: Output
    ): Int {
        var quiet = false
        var bare = false
        var initialBranch = "main"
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
                argument == "--" -> {
                    index++
                    while (index < args.size) {
                        if (directory != null) throw CliFailure("too many arguments")
                        directory = args[index]
                        index++
                    }
                    break
                }
                argument.startsWith("-") -> throw CliFailure("unknown option: $argument")
                else -> {
                    if (directory != null) throw CliFailure("too many arguments")
                    directory = argument
                }
            }
            index++
        }

        val target = resolvePath(workDir, directory ?: ".")
        val previewGitDir = when {
            gitDirOption != null -> gitDirOption
            bare -> target
            else -> resolveDotGit(target)
        }
        val existed = looksLikeGitDir(previewGitDir)

        val repository = when {
            gitDirOption != null && bare -> Repository.init(
                NioFileStore(gitDirOption), null, initialBranch
            )
            gitDirOption != null -> Repository.init(
                NioFileStore(gitDirOption), NioFileStore(target), initialBranch
            )
            else -> JvmRepository.init(target, bare, initialBranch)
        }

        val gitDirPath = (repository.gitDir as NioFileStore).root
        if (!quiet) {
            val display = displayPath(gitDirPath)
            val prefix = if (existed) "Reinitialized existing" else "Initialized empty"
            out.line("$prefix kGit repository in $display")
        }
        return 0
    }

    private fun commandHashObject(
        args: List<String>,
        workDir: Path,
        gitDirOption: Path?,
        out: Output,
        stdin: InputStream
    ): Int {
        var type = ObjectType.BLOB
        var write = false
        var stdinMode = false
        var literally = false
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
                    argument == "--stdin" -> stdinMode = true
                    argument == "--literally" -> literally = true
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
                        throw CliFailure("usage: kgit hash-object [-t <type>] [-w] [--stdin] [<file>...]")
                    argument.startsWith("-") -> throw CliFailure("unknown option: $argument")
                    else -> files.add(argument)
                }
            }
            index++
        }

        if (stdinMode && files.isNotEmpty()) {
            throw CliFailure("cannot use --stdin together with file arguments")
        }
        // Like Git, doing nothing is a successful no-op: stdin is only read when
        // --stdin is given explicitly.
        if (!stdinMode && files.isEmpty()) return 0

        val repository = if (write) openRepository(workDir, gitDirOption) else null
        val inputs: List<ByteArray> = if (stdinMode) {
            listOf(stdin.readBytes())
        } else {
            files.map { name ->
                val path = resolvePath(workDir, name)
                if (!Files.isRegularFile(path)) {
                    throw CliFailure("could not open '$name' for reading")
                }
                Files.readAllBytes(path)
            }
        }

        for (data in inputs) {
            if (!literally && type != ObjectType.BLOB) {
                try {
                    GitObjectCodec.decode(type, data)
                } catch (_: Exception) {
                    throw CliFailure("refusing to create malformed object")
                }
            }
            val id = repository?.objectDatabase?.insert(type, data)
                ?: GitObjectCodec.hashObject(type, data)
            out.line(id.name())
        }
        return 0
    }

    private fun commandCatFile(
        args: List<String>,
        workDir: Path,
        gitDirOption: Path?,
        out: Output
    ): Int {
        var mode: Char? = null
        var objectSpec: String? = null
        var afterTerminator = false
        for (argument in args) {
            if (afterTerminator) {
                if (objectSpec != null) throw CliFailure("too many arguments")
                objectSpec = argument
                continue
            }
            when (argument) {
                "--" -> afterTerminator = true
                "-t", "-s", "-p", "-e" -> {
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
                "-h", "--help" -> throw CliFailure(
                    "usage: kgit cat-file (-t|-s|-p|-e) <object>"
                )
                else -> {
                    if (argument.startsWith("-") && argument.length > 1) {
                        throw CliFailure("unknown option: $argument")
                    }
                    if (objectSpec != null) throw CliFailure("too many arguments")
                    objectSpec = argument
                }
            }
        }
        val selectedMode = mode
            ?: throw CliFailure("usage: kgit cat-file (-t|-s|-p|-e) <object>")
        val spec = objectSpec
            ?: throw CliFailure("usage: kgit cat-file (-t|-s|-p|-e) <object>")

        val repository = openRepository(workDir, gitDirOption)
        val id = RevisionParser(repository).resolve(spec)

        if (selectedMode == 'e') {
            return try {
                repository.objectDatabase.readRaw(id)
                0
            } catch (_: NoSuchObjectException) {
                1
            }
        }

        val raw = repository.objectDatabase.readRaw(id)
        when (selectedMode) {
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
            else -> throw CliFailure("unknown cat-file mode: -$selectedMode")
        }
        return 0
    }

    private fun commandRevParse(
        args: List<String>,
        workDir: Path,
        gitDirOption: Path?,
        out: Output,
        err: Output
    ): Int {
        var verify = false
        var showGitDir = false
        var showTopLevel = false
        var isInsideWorkTree = false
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
                argument == "--short" -> shortLength = 7
                argument.startsWith("--short=") -> {
                    val value = argument.substringAfter('=')
                    shortLength = value.toIntOrNull()
                        ?: throw CliFailure("invalid abbreviation length: $value")
                }
                argument == "--git-dir" -> showGitDir = true
                argument == "--show-toplevel" -> showTopLevel = true
                argument == "--is-inside-work-tree" -> isInsideWorkTree = true
                argument == "--abbrev-ref" -> abbrevRef = true
                argument == "-h" || argument == "--help" -> throw CliFailure(
                    "usage: kgit rev-parse [--verify] [--short[=<n>]] [--git-dir] " +
                        "[--show-toplevel] [--is-inside-work-tree] [--abbrev-ref] <args>"
                )
                argument.startsWith("-") -> throw CliFailure("unknown option: $argument")
                else -> revisions.add(argument)
            }
        }
        if (shortLength != null && shortLength !in 1..40) {
            throw CliFailure("abbreviation length must be between 1 and 40")
        }
        if (verify && revisions.size != 1) {
            throw CliFailure("--verify requires exactly one revision")
        }

        val repository = openRepository(workDir, gitDirOption)
        if (showGitDir) {
            val gitDirPath = (repository.gitDir as NioFileStore).root
            val output = when {
                workDir == gitDirPath -> "."
                workDir == gitDirPath.parent && gitDirPath.fileName?.toString() == ".git" -> ".git"
                else -> gitDirPath.toString()
            }
            out.line(output)
        }
        if (showTopLevel) {
            val workTree = repository.workTree as? NioFileStore
                ?: throw CliFailure("this operation must be run in a work tree")
            out.line(workTree.root.toString())
        }
        if (isInsideWorkTree) {
            val workTreeRoot = (repository.workTree as? NioFileStore)?.root
            val gitDirRoot = (repository.gitDir as NioFileStore).root
            val inside = workTreeRoot != null &&
                workDir.startsWith(workTreeRoot) &&
                !workDir.startsWith(gitDirRoot)
            out.line(if (inside) "true" else "false")
        }

        if (revisions.isEmpty()) {
            if (!showGitDir && !showTopLevel && !isInsideWorkTree) {
                throw CliFailure(
                    "usage: kgit rev-parse [--verify] [--short[=<n>]] [--git-dir] " +
                        "[--show-toplevel] [--is-inside-work-tree] [--abbrev-ref] <args>"
                )
            }
            return 0
        }

        val parser = RevisionParser(repository)
        for (spec in revisions) {
            if (abbrevRef) {
                if (verify) parser.resolve(spec)
                out.line(parser.abbreviateRefName(spec))
                continue
            }
            val id = parser.resolve(spec)
            if (shortLength != null) {
                out.line(abbreviate(repository, id, shortLength))
            } else {
                out.line(id.name())
            }
        }
        return 0
    }

    private fun commandUpdateRef(
        args: List<String>,
        workDir: Path,
        gitDirOption: Path?
    ): Int {
        var delete = false
        var noDeref = false
        var afterTerminator = false
        val positional = mutableListOf<String>()
        for (argument in args) {
            if (afterTerminator) {
                positional.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "-d" -> delete = true
                argument == "--no-deref" -> noDeref = true
                argument == "-h" || argument == "--help" -> throw CliFailure(
                    "usage: kgit update-ref [-d] [--no-deref] <ref> [<newvalue> [<oldvalue>]]"
                )
                argument.startsWith("-") -> throw CliFailure("unknown option: $argument")
                else -> positional.add(argument)
            }
        }
        if (positional.isEmpty()) {
            throw CliFailure(
                "usage: kgit update-ref [-d] [--no-deref] <ref> [<newvalue> [<oldvalue>]]"
            )
        }
        if (delete && positional.size > 2) throw CliFailure("too many arguments")
        if (!delete && positional.size > 3) throw CliFailure("too many arguments")

        val repository = openRepository(workDir, gitDirOption)
        val database = repository.refDatabase
        val refName = if (noDeref) positional[0] else dereference(database, positional[0])
        val parser = RevisionParser(repository)

        if (delete) {
            val expected = positional.getOrNull(1)?.let { resolveExpected(parser, it) }
            database.delete(refName, expected)
            return 0
        }

        val newValue = positional.getOrNull(1)
            ?: throw CliFailure("missing new value for $refName")
        val expected = positional.getOrNull(2)?.let { resolveExpected(parser, it) }

        if (isZeroId(newValue)) {
            database.delete(refName, expected)
            return 0
        }

        val newId = parser.resolve(newValue)
        if (noDeref) {
            database.writeDirect(refName, newId, expected)
        } else {
            database.update(refName, newId, expected)
        }
        return 0
    }

    private fun commandSymbolicRef(
        args: List<String>,
        workDir: Path,
        gitDirOption: Path?,
        out: Output
    ): Int {
        var short = false
        var delete = false
        var afterTerminator = false
        val positional = mutableListOf<String>()
        for (argument in args) {
            if (afterTerminator) {
                positional.add(argument)
                continue
            }
            when {
                argument == "--" -> afterTerminator = true
                argument == "--short" -> short = true
                argument == "-d" || argument == "--delete" -> delete = true
                argument == "-h" || argument == "--help" -> throw CliFailure(
                    "usage: kgit symbolic-ref [--short] [-d] <name> [<target>]"
                )
                argument.startsWith("-") -> throw CliFailure("unknown option: $argument")
                else -> positional.add(argument)
            }
        }
        if (positional.isEmpty() || positional.size > 2) {
            throw CliFailure("usage: kgit symbolic-ref [--short] [-d] <name> [<target>]")
        }
        if (delete && positional.size != 1) throw CliFailure("too many arguments for -d")

        val repository = openRepository(workDir, gitDirOption)
        val database = repository.refDatabase
        val name = positional[0]

        if (delete) {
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
                ?: throw CliFailure("ref $name does not exist")
            if (ref !is SymbolicRef) throw CliFailure("ref $name is not a symbolic ref")
            out.line(if (short) shortenRef(ref.target) else ref.target)
            return 0
        }

        database.link(name, positional[1])
        return 0
    }

    private fun commandShowRef(
        args: List<String>,
        workDir: Path,
        gitDirOption: Path?,
        out: Output,
        err: Output
    ): Int {
        var includeHead = false
        var onlyHeads = false
        var onlyTags = false
        var verify = false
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
                argument == "--heads" -> onlyHeads = true
                argument == "--tags" -> onlyTags = true
                argument == "--verify" -> verify = true
                argument == "-q" || argument == "--quiet" -> quiet = true
                argument == "--hash" || argument == "-s" -> hashLength = 40
                argument.startsWith("--hash=") -> {
                    val value = argument.substringAfter('=')
                    hashLength = value.toIntOrNull()
                        ?: throw CliFailure("invalid hash length: $value")
                    if (hashLength !in 1..40) {
                        throw CliFailure("hash length must be between 1 and 40")
                    }
                }
                argument == "-h" || argument == "--help" -> throw CliFailure(
                    "usage: kgit show-ref [--head] [--heads] [--tags] [--verify] " +
                        "[--hash[=<n>]|-s] [<ref>...]"
                )
                argument.startsWith("-") -> throw CliFailure("unknown option: $argument")
                else -> patterns.add(argument)
            }
        }

        val repository = openRepository(workDir, gitDirOption)
        val database = repository.refDatabase

        fun emit(name: String, id: ObjectId) {
            if (hashLength != null) {
                out.line(id.name().substring(0, hashLength))
            } else {
                out.line("${id.name()} $name")
            }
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
            printed++
        }
        return if (printed == 0) 1 else 0
    }

    private fun commandAdd(
        args: List<String>,
        workDir: Path,
        gitDirOption: Path?
    ): Int {
        var all = false
        var update = false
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
                argument == "-A" || argument == "--all" -> all = true
                argument == "-u" || argument == "--update" -> update = true
                argument == "-f" || argument == "--force" -> force = true
                argument == "-h" || argument == "--help" -> throw CliFailure(
                    "usage: kgit add [-A|--all] [-u|--update] [-f|--force] [--] <pathspec>..."
                )
                argument.startsWith("--") -> throw CliFailure("unknown option: $argument")
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            'A' -> all = true
                            'u' -> update = true
                            'f' -> force = true
                            else -> throw CliFailure("unknown option: -$flag")
                        }
                    }
                }
                else -> pathspecs.add(argument)
            }
        }

        if (all && update) {
            throw CliFailure("options '-u/--update' and '-A/--all' cannot be used together")
        }

        val repository = openRepository(workDir, gitDirOption)
        IndexOperations(repository).add(
            pathspecs = pathspecs,
            updateOnly = update,
            all = all,
            force = force
        )
        return 0
    }

    private fun commandRemove(
        args: List<String>,
        workDir: Path,
        gitDirOption: Path?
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
                argument == "-h" || argument == "--help" -> throw CliFailure(
                    "usage: kgit rm [-r] [--cached] [-f] [--] <pathspec>..."
                )
                argument.startsWith("--") -> throw CliFailure("unknown option: $argument")
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            'r' -> recursive = true
                            'f' -> force = true
                            else -> throw CliFailure("unknown option: -$flag")
                        }
                    }
                }
                else -> pathspecs.add(argument)
            }
        }

        val repository = openRepository(workDir, gitDirOption)
        IndexOperations(repository).remove(
            pathspecs = pathspecs,
            cached = cached,
            force = force,
            recursive = recursive
        )
        return 0
    }

    private fun commandLsFiles(
        args: List<String>,
        workDir: Path,
        gitDirOption: Path?,
        out: Output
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
                argument == "-h" || argument == "--help" -> throw CliFailure(
                    "usage: kgit ls-files [-s|--stage] [-c|--cached] [-o|--others] " +
                        "[-d|--deleted] [-m|--modified] [--exclude-standard] [-z] [--] " +
                        "[<pathspec>...]"
                )
                argument.startsWith("--") -> throw CliFailure("unknown option: $argument")
                argument.startsWith("-") && argument.length > 1 -> {
                    for (flag in argument.substring(1)) {
                        when (flag) {
                            's' -> showStage = true
                            'c' -> showCached = true
                            'o' -> showOthers = true
                            'd' -> showDeleted = true
                            'm' -> showModified = true
                            'z' -> zeroTerminated = true
                            else -> throw CliFailure("unknown option: -$flag")
                        }
                    }
                }
                else -> rawPathspecs.add(argument)
            }
        }

        val specs = rawPathspecs.map { normalizePathspec(it) }.distinct()
        val repository = openRepository(workDir, gitDirOption)
        val index = repository.indexFile.read()
        val quotePaths = repository.config.getBoolean("core", null, "quotepath") ?: true

        fun inPathspec(path: String): Boolean =
            specs.isEmpty() || specs.any { spec ->
                spec.isEmpty() || path == spec || path.startsWith("$spec/")
            }

        val items = mutableListOf<LsItem>()
        val anySelector = showOthers || showDeleted || showModified
        if (showCached || !anySelector) {
            for (entry in index.entries) {
                if (!inPathspec(entry.path)) continue
                items.add(LsItem(entry.pathBytes, entry.mode, entry.objectId, entry.stage))
            }
        }

        if (showDeleted) {
            val workTree = repository.workTree
                ?: throw CliFailure("this operation must be run in a work tree")
            for (entry in index.entries) {
                if (entry.stage != 0 || !inPathspec(entry.path)) continue
                val missing = !workTree.exists(entry.path) ||
                    (!entry.mode.isGitlink && workTree.isDirectory(entry.path))
                if (missing) {
                    items.add(LsItem(entry.pathBytes, entry.mode, entry.objectId, entry.stage))
                }
            }
        }

        if (showModified) {
            val workTree = repository.workTree
                ?: throw CliFailure("this operation must be run in a work tree")
            val workingTree = WorkingTree(workTree, IgnoreRules(repository.gitDir, workTree))
            for (entry in index.entries) {
                if (entry.stage != 0 || !inPathspec(entry.path)) continue
                if (!workTree.exists(entry.path) || workTree.isDirectory(entry.path)) continue
                if (!workingTree.isUpToDate(entry)) {
                    items.add(LsItem(entry.pathBytes, entry.mode, entry.objectId, entry.stage))
                }
            }
        }

        if (showOthers) {
            val workTree = repository.workTree
                ?: throw CliFailure("this operation must be run in a work tree")
            val workingTree = WorkingTree(workTree, IgnoreRules(repository.gitDir, workTree))
            val tracked = index.entries.map { it.path }.toHashSet()
            val files = workingTree.walk(
                pathspecs = listOf(""),
                includeIgnored = !excludeStandard
            )
            for (file in files) {
                if (file.path in tracked || !inPathspec(file.path)) continue
                val objectId = GitObjectCodec.hashObject(
                    ObjectType.BLOB,
                    workingTree.readContent(file)
                )
                items.add(
                    LsItem(file.path.encodeToByteArray(), file.mode, objectId, 0)
                )
            }
        }

        if (items.isEmpty()) return 1

        items.sortWith { left, right ->
            val byPath = comparePathBytes(left.pathBytes, right.pathBytes)
            if (byPath != 0) byPath else left.stage.compareTo(right.stage)
        }

        for (item in items) {
            if (showStage) {
                out.text(
                    item.mode.toString().padStart(6, '0') + " " +
                        item.objectId.name() + " " + item.stage + "\t"
                )
            }
            if (zeroTerminated) {
                out.bytes(item.pathBytes)
                out.bytes(byteArrayOf(0))
            } else {
                out.bytes(quotePathBytes(item.pathBytes, quotePaths))
                out.line()
            }
        }
        return 0
    }

    private data class LsItem(
        val pathBytes: ByteArray,
        val mode: FileMode,
        val objectId: ObjectId,
        val stage: Int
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

    private fun normalizePathspec(value: String): String {
        require('\u0000' !in value) { "path must not contain NUL: $value" }
        require(!value.startsWith("/") && !value.startsWith("\\")) {
            "absolute paths are not allowed: $value"
        }
        val components = ArrayList<String>()
        for (component in value.replace('\\', '/').split('/')) {
            when (component) {
                "", "." -> Unit
                ".." -> throw IllegalArgumentException("path escapes the repository: $value")
                else -> components.add(component)
            }
        }
        return components.joinToString("/")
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
        if (length < 4) return id.name().substring(0, length)
        var current = length
        while (current < ObjectId.HEX_CHARS) {
            val prefix = id.name().substring(0, current)
            val matches = repository.objectDatabase.resolveAbbrev(prefix)
            if (matches.size <= 1) return prefix
            current++
        }
        return id.name()
    }

    private fun shortenRef(name: String): String = when {
        name.startsWith("refs/heads/") -> name.removePrefix("refs/heads/")
        name.startsWith("refs/tags/") -> name.removePrefix("refs/tags/")
        name.startsWith("refs/remotes/") -> name.removePrefix("refs/remotes/")
        name == "HEAD" -> "HEAD"
        else -> name
    }

    private fun quotePathBytes(bytes: ByteArray, quoteHighBytes: Boolean): ByteArray {
        var needsQuoting = false
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            if (value < 0x20 || value == '"'.code || value == '\\'.code) {
                needsQuoting = true
                break
            }
            if (quoteHighBytes && value >= 0x7F) {
                needsQuoting = true
                break
            }
        }
        if (!needsQuoting) return bytes

        val result = ByteArrayBuilder(bytes.size + 8)
        result.writeByte('"'.code)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            when (value) {
                0x07 -> result.writeAscii("\\a")
                0x08 -> result.writeAscii("\\b")
                0x09 -> result.writeAscii("\\t")
                0x0A -> result.writeAscii("\\n")
                0x0B -> result.writeAscii("\\v")
                0x0C -> result.writeAscii("\\f")
                0x0D -> result.writeAscii("\\r")
                '"'.code -> result.writeAscii("\\\"")
                '\\'.code -> result.writeAscii("\\\\")
                else -> {
                    if (value < 0x20 || (quoteHighBytes && value >= 0x7F)) {
                        result.writeByte('\\'.code)
                        result.writeByte('0'.code + ((value shr 6) and 0x07))
                        result.writeByte('0'.code + ((value shr 3) and 0x07))
                        result.writeByte('0'.code + (value and 0x07))
                    } else {
                        result.writeByte(value)
                    }
                }
            }
        }
        result.writeByte('"'.code)
        return result.toByteArray()
    }

    private fun matchesPattern(name: String, pattern: String): Boolean {
        if (name == pattern || name.endsWith("/$pattern")) return true
        if ('*' in pattern || '?' in pattern) {
            val regex = buildString {
                append('^')
                for (character in pattern) {
                    when (character) {
                        '*' -> append(".*")
                        '?' -> append('.')
                        '.', '\\', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|' -> {
                            append('\\')
                            append(character)
                        }
                        else -> append(character)
                    }
                }
                append('$')
            }
            return Regex(regex).matches(name)
        }
        return false
    }

    private fun openRepository(workDir: Path, gitDirOption: Path?): Repository =
        if (gitDirOption != null) {
            JvmRepository.openGitDir(gitDirOption)
        } else {
            JvmRepository.discover(workDir)
        }

    private fun resolvePath(base: Path, value: String): Path {
        val path = Path.of(value)
        return if (path.isAbsolute) path.normalize() else base.resolve(path).normalize()
    }

    private fun resolveDotGit(workTree: Path): Path {
        val dotGit = workTree.resolve(".git")
        if (Files.isRegularFile(dotGit)) {
            val text = try {
                Files.readString(dotGit)
            } catch (_: IOException) {
                return dotGit
            }
            val line = text.lineSequence().firstOrNull()?.trim() ?: return dotGit
            if (line.startsWith("gitdir:")) {
                val value = line.substringAfter("gitdir:").trim()
                if (value.isNotEmpty()) {
                    val referenced = Path.of(value)
                    return if (referenced.isAbsolute) {
                        referenced.normalize()
                    } else {
                        workTree.resolve(referenced).normalize()
                    }
                }
            }
        }
        return dotGit
    }

    private fun looksLikeGitDir(path: Path): Boolean =
        Files.isRegularFile(path.resolve("HEAD")) &&
            Files.isDirectory(path.resolve("objects")) &&
            Files.isDirectory(path.resolve("refs"))

    private fun displayPath(path: Path): String {
        val text = path.toString().replace('\\', '/')
        return if (text.endsWith("/")) text else "$text/"
    }

    private fun parseObjectType(value: String): ObjectType =
        try {
            ObjectType.fromString(value.lowercase())
        } catch (_: IllegalArgumentException) {
            throw CliFailure("invalid object type: $value")
        }

    private class Output(private val stream: OutputStream) {
        fun bytes(data: ByteArray) {
            stream.write(data)
        }

        fun text(value: String) {
            bytes(value.encodeToByteArray())
        }

        fun line(value: String = "") {
            text(value)
            stream.write('\n'.code)
        }
    }

    private class CliFailure(
        message: String,
        val exitCode: Int = 128,
        val prefix: String = "fatal"
    ) : RuntimeException(message)

    private val HELP = """
        usage: kgit [-C <path>] [--git-dir <path>] <command> [<args>]

        Commands:
          init          Create an empty repository
          hash-object   Compute object ids and optionally store blobs
          cat-file      Inspect objects
          rev-parse     Resolve revisions
          update-ref    Update or delete refs
          symbolic-ref  Read or write symbolic refs
          show-ref      List refs
          add           Add file contents to the index
          rm            Remove files from the working tree and index
          ls-files      Show information about files in the index and working tree

        Options:
          -C <path>          Run as if started in <path>
          --git-dir <path>   Use <path> as the Git directory
          --version          Show the kGit version
          -h, --help         Show this help
    """.trimIndent() + "\n"
}

/** Top-level convenience alias for [Cli.execute]. */
fun execute(
    args: List<String>,
    cwd: Path,
    stdout: OutputStream,
    stderr: OutputStream,
    stdin: InputStream = System.`in`
): Int = Cli.execute(args, cwd, stdout, stderr, stdin)
