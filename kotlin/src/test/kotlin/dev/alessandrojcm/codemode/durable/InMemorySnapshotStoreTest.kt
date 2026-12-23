package dev.alessandrojcm.codemode.durable

class InMemorySnapshotStoreTest : SnapshotStoreContract() {
    override suspend fun newStore(): SnapshotStore = InMemorySnapshotStore()
}
