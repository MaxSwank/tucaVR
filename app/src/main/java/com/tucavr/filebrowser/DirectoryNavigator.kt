package com.tucavr.filebrowser

import java.io.File

class DirectoryNavigator(rootDir: File) {
    private val backStack = ArrayDeque<File>()

    var rootPath: File = rootDir
        private set

    var currentPath: File = rootDir
        private set

    fun enter(dir: File) {
        require(dir.isDirectory) { "Not a directory: ${dir.absolutePath}" }
        backStack.addLast(currentPath)
        currentPath = dir
    }

    fun resetRoot(newRoot: File) {
        require(newRoot.isDirectory) { "Not a directory: ${newRoot.absolutePath}" }
        backStack.clear()
        rootPath = newRoot
        currentPath = newRoot
    }

    fun goBack(): Boolean {
        val previous = backStack.removeLastOrNull() ?: return false
        currentPath = previous
        return true
    }

    fun canGoBack(): Boolean = backStack.isNotEmpty()
}
