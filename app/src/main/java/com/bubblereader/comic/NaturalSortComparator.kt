package com.bubblereader.comic

object NaturalSortComparator : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val la = a.length
        val lb = b.length

        while (ia < la && ib < lb) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isAsciiDigit() && cb.isAsciiDigit()) {
                val startA = ia
                while (ia < la && a[ia].isAsciiDigit()) {
                    ia++
                }
                val startB = ib
                while (ib < lb && b[ib].isAsciiDigit()) {
                    ib++
                }
                val numCmp = compareNumericRuns(a, startA, ia, b, startB, ib)
                if (numCmp != 0) {
                    return numCmp
                }
            } else {
                val diff = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (diff != 0) {
                    return diff
                }
                ia++
                ib++
            }
        }
        return (la - ia).compareTo(lb - ib)
    }

    private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

    private fun compareNumericRuns(
        a: String,
        startA: Int,
        endA: Int,
        b: String,
        startB: Int,
        endB: Int,
    ): Int {
        var nzA = startA
        while (nzA < endA && a[nzA] == '0') {
            nzA++
        }
        var nzB = startB
        while (nzB < endB && b[nzB] == '0') {
            nzB++
        }
        val lenA = endA - nzA
        val lenB = endB - nzB
        if (lenA != lenB) {
            return lenA.compareTo(lenB)
        }
        for (i in 0 until lenA) {
            val diff = a[nzA + i].compareTo(b[nzB + i])
            if (diff != 0) {
                return diff
            }
        }
        return (endA - startA).compareTo(endB - startB)
    }
}
