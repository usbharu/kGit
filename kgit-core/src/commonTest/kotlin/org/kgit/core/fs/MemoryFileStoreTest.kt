package org.kgit.core.fs

class MemoryFileStoreTest : FileStoreContractTest() {
    override fun newStore(): FileStore = MemoryFileStore()
}
