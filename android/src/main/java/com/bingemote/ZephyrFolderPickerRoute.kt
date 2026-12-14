package com.bingemote

import com.zephyr.remote.ZephyrClient

internal fun zephyrFolderLoader(store: Store): ((String, (String, String) -> String) -> FolderLoad)? =
    if (store.selectedSource == Source.ZEPHYR) { path, childPath -> loadZephyrFolder(store, path, childPath) }
    else null

private fun loadZephyrFolder(store: Store, path: String, childPath: (String, String) -> String): FolderLoad {
    return try {
        val zt = store.zephyrTarget()
            ?: return FolderLoad.Failed("Zephyr PC isn't paired yet. Pair it in Settings > Connected Sources.")
        val names = ZephyrClient.libraryBrowse(zt, path)
        if (!zt.same(store.zephyrTarget())) return FolderLoad.Failed("The PC changed while this loaded. Try again.")
        val dirs = names.filter { it.dir }.map { BrowseItem(name = it.name, isDir = true, path = childPath(path, it.name), uri = "", sizeBytes = 0L) }
        FolderLoad.Loaded(FolderListing(dirs, true) { folder ->
            try {
                ZephyrClient.setLibraryFolder(zt, folder)
                FolderSelectionSave.Saved
            } catch (e: ZephyrClient.PairingChanged) { FolderSelectionSave.Failed(e.message)
            } catch (e: ZephyrClient.PinUnavailable) { FolderSelectionSave.Failed(e.message)
            } catch (e: Exception) { FolderSelectionSave.Failed() }
        })
    } catch (e: Exception) {
        FolderLoad.Failed(if (e is ZephyrClient.PairingChanged || e is ZephyrClient.PinUnavailable) e.message ?: "Couldn't open that folder." else "Couldn't open that folder. Check Zephyr Player is open on the PC.")
    }
}
