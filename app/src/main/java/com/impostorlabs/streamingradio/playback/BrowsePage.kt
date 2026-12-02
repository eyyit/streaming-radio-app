package com.impostorlabs.streamingradio.playback

/** Only records inside the requested page reach the converter. */
object BrowsePage {
    fun <T, R> map(items: List<T>, page: Int, pageSize: Int, convert: (T) -> R): List<R> {
        require(page >= 0 && pageSize > 0)

        val selection = pageWindow(items.size, page, pageSize)
        val records = items.subList(selection.startInclusive, selection.endExclusive)
        return records.map(convert)
    }

    private fun pageWindow(itemCount: Int, page: Int, pageSize: Int): PageWindow {
        // Widen before multiplying; narrow only after clipping to the list boundary.
        val requestedStart = page.toLong() * pageSize.toLong()
        val listBoundary = itemCount.toLong()
        if (requestedStart >= listBoundary) {
            return PageWindow(itemCount, itemCount)
        }

        val requestedEnd = requestedStart + pageSize.toLong()
        val pageBoundary = minOf(requestedEnd, listBoundary)
        return PageWindow(requestedStart.toInt(), pageBoundary.toInt())
    }

    private data class PageWindow(
        val startInclusive: Int,
        val endExclusive: Int
    )
}
