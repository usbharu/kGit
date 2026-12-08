package org.kgit.core.fs

import org.kgit.core.testing.MutationTest

@MutationTest
class MemoryFileStoreTest : FileStoreContractTest() {
    override fun newStore(): FileStore = MemoryFileStore()
}
