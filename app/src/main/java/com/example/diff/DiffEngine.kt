package com.example.diff

import androidx.compose.runtime.Immutable

enum class DiffType {
    EQUAL, INSERT, DELETE, MODIFIED
}

@Immutable
data class DiffItem<T>(
    val type: DiffType,
    val value: T,
    val originalIndex: Int? = null,
    val revisedIndex: Int? = null,
    // For MODIFIED type, we can have character level diff details
    val subHighlights: List<SubRange>? = null
)

@Immutable
data class SubRange(
    val start: Int,
    val end: Int
)

data class DiffOptions(
    val ignoreWhitespace: Boolean = false,
    val ignoreEmptyLines: Boolean = false,
    val matchCase: Boolean = true,
    val ignoredLineKeywords: List<String> = emptyList()
)

object MyersDiff {
    fun diff(
        original: List<String>,
        revised: List<String>,
        options: DiffOptions,
        postProcess: Boolean = true
    ): List<DiffItem<String>> {
        // Preprocess lines if required
        val processedOriginal = original.map { preprocess(it, options) }
        val processedRevised = revised.map { preprocess(it, options) }

        val origIndices = original.indices.filter {
            (!options.ignoreEmptyLines || original[it].isNotBlank()) &&
            (options.ignoredLineKeywords.isEmpty() || !options.ignoredLineKeywords.any { kw -> original[it].contains(kw, ignoreCase = !options.matchCase) })
        }
        val revIndices = revised.indices.filter {
            (!options.ignoreEmptyLines || revised[it].isNotBlank()) &&
            (options.ignoredLineKeywords.isEmpty() || !options.ignoredLineKeywords.any { kw -> revised[it].contains(kw, ignoreCase = !options.matchCase) })
        }

        val n = origIndices.size
        val m = revIndices.size

        if (n == 0 && m == 0) return emptyList()
        if (n == 0) {
            return revIndices.map { idx -> DiffItem(DiffType.INSERT, revised[idx], revisedIndex = idx) }
        }
        if (m == 0) {
            return origIndices.map { idx -> DiffItem(DiffType.DELETE, original[idx], originalIndex = idx) }
        }

        // 1. Trim common prefix
        var start = 0
        while (start < n && start < m && processedOriginal[origIndices[start]] == processedRevised[revIndices[start]]) {
            start++
        }

        // 2. Trim common suffix
        var endOrig = n - 1
        var endRev = m - 1
        while (endOrig >= start && endRev >= start && processedOriginal[origIndices[endOrig]] == processedRevised[revIndices[endRev]]) {
            endOrig--
            endRev--
        }

        val rawResult = ArrayList<DiffItem<String>>()

        // Add prefix items
        for (i in 0 until start) {
            val realX = origIndices[i]
            val realY = revIndices[i]
            rawResult.add(DiffItem(DiffType.EQUAL, original[realX], originalIndex = realX, revisedIndex = realY))
        }

        val subN = endOrig - start + 1
        val subM = endRev - start + 1

        if (subN == 0 && subM > 0) {
            for (j in start..endRev) {
                val realY = revIndices[j]
                rawResult.add(DiffItem(DiffType.INSERT, revised[realY], revisedIndex = realY))
            }
        } else if (subN > 0 && subM == 0) {
            for (i in start..endOrig) {
                val realX = origIndices[i]
                rawResult.add(DiffItem(DiffType.DELETE, original[realX], originalIndex = realX))
            }
        } else if (subN > 0 && subM > 0) {
            // Myers Diff algorithm on the differing middle window
            val max = subN + subM
            val maxD = minOf(max, 2000) // Limit for totally divergent files (trace memory is ~maxD^2 ints)
            val off = max + 1
            val v = IntArray(2 * max + 3)
            val trace = ArrayList<IntArray>()

            var found = false
            for (d in 0..maxD) {
                // Only the diagonals -d-1..d+1 can be read in later rounds / backtracking: keep just that slice.
                trace.add(v.copyOfRange(off - d - 1, off + d + 2))

                for (k in -d..d step 2) {
                    val idx = k + off
                    var x: Int
                    if (k == -d || (k != d && v[idx - 1] < v[idx + 1])) {
                        x = v[idx + 1]
                    } else {
                        x = v[idx - 1] + 1
                    }
                    var y = x - k

                    while (x < subN && y < subM &&
                        processedOriginal[origIndices[start + x]] == processedRevised[revIndices[start + y]]
                    ) {
                        x++
                        y++
                    }
                    v[idx] = x
                    if (x >= subN && y >= subM) {
                        found = true
                        break
                    }
                }
                if (found) break
            }

            if (found) {
                // Backtracking
                val path = ArrayList<Pair<Int, Int>>()
                var currX = subN
                var currY = subM
                var d = trace.size - 1

                while (currX > 0 || currY > 0) {
                    if (d < 0) break
                    val k = currX - currY
                    val vD = trace[d]
                    val si = k + d + 1

                    val kPrev = if (k == -d || (k != d && vD[si - 1] < vD[si + 1])) {
                        k + 1
                    } else {
                        k - 1
                    }
                    val prevX = vD[kPrev + d + 1]
                    val prevY = prevX - kPrev

                    while (currX > prevX && currY > prevY) {
                        path.add((currX - 1) to (currY - 1))
                        currX--
                        currY--
                    }

                    if (currX > 0 || currY > 0) {
                        path.add(currX to currY)
                    }

                    currX = prevX
                    currY = prevY
                    d--
                }

                path.reverse()

                var lastX = 0
                var lastY = 0

                for (step in path) {
                    val px = step.first
                    val py = step.second
                    if (px == lastX && py == lastY + 1) {
                        val realY = revIndices[start + lastY]
                        rawResult.add(DiffItem(DiffType.INSERT, revised[realY], revisedIndex = realY))
                        lastY++
                    } else if (px == lastX + 1 && py == lastY) {
                        val realX = origIndices[start + lastX]
                        rawResult.add(DiffItem(DiffType.DELETE, original[realX], originalIndex = realX))
                        lastX++
                    } else {
                        val realX = origIndices[start + lastX]
                        val realY = revIndices[start + lastY]
                        rawResult.add(DiffItem(DiffType.EQUAL, original[realX], originalIndex = realX, revisedIndex = realY))
                        lastX++
                        lastY++
                    }
                }

                while (lastX < subN || lastY < subM) {
                    if (lastX < subN && lastY < subM) {
                        val realX = origIndices[start + lastX]
                        val realY = revIndices[start + lastY]
                        rawResult.add(DiffItem(DiffType.EQUAL, original[realX], originalIndex = realX, revisedIndex = realY))
                        lastX++
                        lastY++
                    } else if (lastY < subM) {
                        val realY = revIndices[start + lastY]
                        rawResult.add(DiffItem(DiffType.INSERT, revised[realY], revisedIndex = realY))
                        lastY++
                    } else {
                        val realX = origIndices[start + lastX]
                        rawResult.add(DiffItem(DiffType.DELETE, original[realX], originalIndex = realX))
                        lastX++
                    }
                }
            } else {
                // Fallback for huge divergent blocks to prevent OOM
                for (i in start..endOrig) {
                    val realX = origIndices[i]
                    rawResult.add(DiffItem(DiffType.DELETE, original[realX], originalIndex = realX))
                }
                for (j in start..endRev) {
                    val realY = revIndices[j]
                    rawResult.add(DiffItem(DiffType.INSERT, revised[realY], revisedIndex = realY))
                }
            }
        }

        // Add suffix items
        val suffixCount = n - 1 - endOrig
        for (i in 0 until suffixCount) {
            val realX = origIndices[endOrig + 1 + i]
            val realY = revIndices[endRev + 1 + i]
            rawResult.add(DiffItem(DiffType.EQUAL, original[realX], originalIndex = realX, revisedIndex = realY))
        }

        // Interleave ignored empty lines if requested (lines with ignored keywords remain excluded)
        val finalResult = if (options.ignoreEmptyLines) {
            val combined = ArrayList<DiffItem<String>>()
            var origPtr = 0
            var revPtr = 0
            var rawIdx = 0

            while (origPtr < original.size || revPtr < revised.size) {
                val nextRaw = if (rawIdx < rawResult.size) rawResult[rawIdx] else null

                if (nextRaw != null) {
                    val targetOrig = nextRaw.originalIndex
                    val targetRev = nextRaw.revisedIndex

                    while (targetOrig != null && origPtr < targetOrig) {
                        if (original[origPtr].isBlank()) {
                            combined.add(DiffItem(DiffType.EQUAL, original[origPtr], originalIndex = origPtr))
                        }
                        origPtr++
                    }
                    while (targetRev != null && revPtr < targetRev) {
                        if (revised[revPtr].isBlank()) {
                            combined.add(DiffItem(DiffType.EQUAL, revised[revPtr], revisedIndex = revPtr))
                        }
                        revPtr++
                    }

                    combined.add(nextRaw)
                    if (targetOrig != null) origPtr = targetOrig + 1
                    if (targetRev != null) revPtr = targetRev + 1
                    rawIdx++
                } else {
                    while (origPtr < original.size) {
                        if (original[origPtr].isBlank()) {
                            combined.add(DiffItem(DiffType.EQUAL, original[origPtr], originalIndex = origPtr))
                        }
                        origPtr++
                    }
                    while (revPtr < revised.size) {
                        if (revised[revPtr].isBlank()) {
                            combined.add(DiffItem(DiffType.EQUAL, revised[revPtr], revisedIndex = revPtr))
                        }
                        revPtr++
                    }
                }
            }
            combined
        } else {
            rawResult
        }

        // Post-process to merge matching Delete + Insert lines into MODIFIED status
        return if (postProcess) postProcessModifiedLines(finalResult) else finalResult
    }

    private val WHITESPACE_REGEX = Regex("\\s+")

    private fun preprocess(line: String, options: DiffOptions): String {
        var res = line
        if (!options.matchCase) {
            res = res.lowercase()
        }
        if (options.ignoreWhitespace) {
            // Trim and replace multiple spaces/tabs with single space
            res = res.trim().replace(WHITESPACE_REGEX, " ")
        }
        return res
    }

    private const val PAIR_MATCH_WINDOW = 8
    private const val PAIR_MIN_SIMILARITY = 0.4f

    /** Cheap similarity: shared prefix + shared suffix relative to the longer line. */
    private fun lineSimilarity(a: String, b: String): Float {
        val x = a.trim()
        val y = b.trim()
        val maxLen = maxOf(x.length, y.length)
        if (maxLen == 0) return 1f
        val minLen = minOf(x.length, y.length)
        var p = 0
        while (p < minLen && x[p] == y[p]) p++
        var s = 0
        while (s < minLen - p && x[x.length - 1 - s] == y[y.length - 1 - s]) s++
        return (p + s).toFloat() / maxLen
    }

    /**
     * Pairs lines of a DELETE run with lines of the INSERT run that follows it into MODIFIED pairs
     * (original line, revised line). Previously only the LAST delete and the FIRST insert of a block
     * were paired, which produced misleading "D D MODIFIED I I" output for multi-line changes.
     */
    private fun postProcessModifiedLines(items: List<DiffItem<String>>): List<DiffItem<String>> {
        val result = ArrayList<DiffItem<String>>(items.size)
        val size = items.size
        var i = 0
        while (i < size) {
            if (items[i].type != DiffType.DELETE) {
                result.add(items[i])
                i++
                continue
            }
            var j = i
            while (j < size && items[j].type == DiffType.DELETE) j++
            var k = j
            while (k < size && items[k].type == DiffType.INSERT) k++
            val nDel = j - i
            val nIns = k - j
            if (nIns == 0) {
                for (t in i until j) result.add(items[t])
                i = j
                continue
            }

            val pairWith = IntArray(nDel) { -1 }
            if (nDel == 1 && nIns == 1) {
                pairWith[0] = 0
            } else {
                var lastIns = -1
                for (d in 0 until nDel) {
                    var best = -1
                    var bestScore = PAIR_MIN_SIMILARITY - 0.001f
                    val from = lastIns + 1
                    val to = minOf(nIns - 1, from + PAIR_MATCH_WINDOW)
                    var t = from
                    while (t <= to) {
                        val sc = lineSimilarity(items[i + d].value, items[j + t].value)
                        if (sc > bestScore) {
                            bestScore = sc
                            best = t
                        }
                        t++
                    }
                    if (best >= 0) {
                        pairWith[d] = best
                        lastIns = best
                    }
                }
            }

            var di = 0
            var ii = 0
            for (d in 0 until nDel) {
                val t = pairWith[d]
                if (t < 0) continue
                while (di < d) { result.add(items[i + di]); di++ }
                while (ii < t) { result.add(items[j + ii]); ii++ }
                val cur = items[i + d]
                val nxt = items[j + t]
                val subDiffs = computeIntraLineDiff(cur.value, nxt.value)
                result.add(
                    DiffItem(
                        type = DiffType.MODIFIED,
                        value = cur.value,
                        originalIndex = cur.originalIndex,
                        revisedIndex = null,
                        subHighlights = subDiffs.first
                    )
                )
                result.add(
                    DiffItem(
                        type = DiffType.MODIFIED,
                        value = nxt.value,
                        originalIndex = null,
                        revisedIndex = nxt.revisedIndex,
                        subHighlights = subDiffs.second
                    )
                )
                di = d + 1
                ii = t + 1
            }
            while (di < nDel) { result.add(items[i + di]); di++ }
            while (ii < nIns) { result.add(items[j + ii]); ii++ }
            i = k
        }
        return result
    }

    data class Token(val text: String, val start: Int, val end: Int)

    private fun tokenizeWithOffsets(s: String): List<Token> {
        val tokens = ArrayList<Token>()
        val sb = StringBuilder()
        var lastType = 0 // 1 = letter/digit, 2 = whitespace, 3 = other (punctuation)
        var startOffset = 0
        for (i in s.indices) {
            val ch = s[i]
            val type = when {
                ch.isLetterOrDigit() -> 1
                ch.isWhitespace() -> 2
                else -> 3
            }
            if (sb.isNotEmpty() && (type != lastType || type == 3)) {
                tokens.add(Token(sb.toString(), startOffset, i))
                sb.setLength(0)
                startOffset = i
            }
            sb.append(ch)
            lastType = type
        }
        if (sb.isNotEmpty()) {
            tokens.add(Token(sb.toString(), startOffset, s.length))
        }
        return tokens
    }

    /**
     * Computes the character-level or word-level differences between two strings.
     * Returns a pair of highlights: (OriginalLineHighlights, RevisedLineHighlights)
     */
    fun computeIntraLineDiff(orig: String, rev: String): Pair<List<SubRange>, List<SubRange>> {
        if (orig.isBlank() || rev.isBlank()) return Pair(emptyList(), emptyList())

        val origTokens = tokenizeWithOffsets(orig)
        val revTokens = tokenizeWithOffsets(rev)

        if (origTokens.isEmpty() || revTokens.isEmpty()) return Pair(emptyList(), emptyList())

        val diffResult = diff(
            origTokens.map { it.text },
            revTokens.map { it.text },
            DiffOptions(matchCase = true, ignoreWhitespace = false, ignoreEmptyLines = false),
            postProcess = false
        )

        val origHighlighted = BooleanArray(origTokens.size)
        val revHighlighted = BooleanArray(revTokens.size)

        for (item in diffResult) {
            if (item.type != DiffType.EQUAL) {
                if (item.originalIndex != null) {
                    origHighlighted[item.originalIndex] = true
                }
                if (item.revisedIndex != null) {
                    revHighlighted[item.revisedIndex] = true
                }
            }
        }

        // Now, merge contiguous highlighted tokens into SubRanges
        val origHighlights = ArrayList<SubRange>()
        var start = -1
        for (idx in origTokens.indices) {
            if (origHighlighted[idx]) {
                if (start == -1) {
                    start = origTokens[idx].start
                }
            } else {
                if (start != -1) {
                    origHighlights.add(SubRange(start, origTokens[idx - 1].end))
                    start = -1
                }
            }
        }
        if (start != -1) {
            origHighlights.add(SubRange(start, origTokens.last().end))
        }

        val revHighlights = ArrayList<SubRange>()
        var startRev = -1
        for (idx in revTokens.indices) {
            if (revHighlighted[idx]) {
                if (startRev == -1) {
                    startRev = revTokens[idx].start
                }
            } else {
                if (startRev != -1) {
                    revHighlights.add(SubRange(startRev, revTokens[idx - 1].end))
                    startRev = -1
                }
            }
        }
        if (startRev != -1) {
            revHighlights.add(SubRange(startRev, revTokens.last().end))
        }

        return Pair(origHighlights, revHighlights)
    }
}
