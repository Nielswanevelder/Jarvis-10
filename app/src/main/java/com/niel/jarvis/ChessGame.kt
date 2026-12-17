package com.niel.jarvis

class Move(val from: Int, val to: Int, val promo: Int = 0) {
    override fun equals(other: Any?): Boolean {
        return other is Move && other.from == from && other.to == to && other.promo == promo
    }

    override fun hashCode(): Int = from * 4096 + to * 8 + promo
}

class ChessGame {

    companion object {
        private val KN = arrayOf(
            intArrayOf(1, 2), intArrayOf(2, 1), intArrayOf(2, -1), intArrayOf(1, -2),
            intArrayOf(-1, -2), intArrayOf(-2, -1), intArrayOf(-2, 1), intArrayOf(-1, 2)
        )
        private val DIRS = arrayOf(
            intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1),
            intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1)
        )
        private val VALUE = intArrayOf(0, 100, 320, 330, 500, 900, 0)

        private val PST_P = intArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0,
            50, 50, 50, 50, 50, 50, 50, 50,
            10, 10, 20, 30, 30, 20, 10, 10,
            5, 5, 10, 25, 25, 10, 5, 5,
            0, 0, 0, 20, 20, 0, 0, 0,
            5, -5, -10, 0, 0, -10, -5, 5,
            5, 10, 10, -20, -20, 10, 10, 5,
            0, 0, 0, 0, 0, 0, 0, 0
        )
        private val PST_N = intArrayOf(
            -50, -40, -30, -30, -30, -30, -40, -50,
            -40, -20, 0, 0, 0, 0, -20, -40,
            -30, 0, 10, 15, 15, 10, 0, -30,
            -30, 5, 15, 20, 20, 15, 5, -30,
            -30, 0, 15, 20, 20, 15, 0, -30,
            -30, 5, 10, 15, 15, 10, 5, -30,
            -40, -20, 0, 5, 5, 0, -20, -40,
            -50, -40, -30, -30, -30, -30, -40, -50
        )
        private val PST_B = intArrayOf(
            -20, -10, -10, -10, -10, -10, -10, -20,
            -10, 0, 0, 0, 0, 0, 0, -10,
            -10, 0, 5, 10, 10, 5, 0, -10,
            -10, 5, 5, 10, 10, 5, 5, -10,
            -10, 0, 10, 10, 10, 10, 0, -10,
            -10, 10, 10, 10, 10, 10, 10, -10,
            -10, 5, 0, 0, 0, 0, 5, -10,
            -20, -10, -10, -10, -10, -10, -10, -20
        )
        private val PST_R = intArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0,
            5, 10, 10, 10, 10, 10, 10, 5,
            -5, 0, 0, 0, 0, 0, 0, -5,
            -5, 0, 0, 0, 0, 0, 0, -5,
            -5, 0, 0, 0, 0, 0, 0, -5,
            -5, 0, 0, 0, 0, 0, 0, -5,
            -5, 0, 0, 0, 0, 0, 0, -5,
            0, 0, 0, 5, 5, 0, 0, 0
        )
        private val PST_Q = intArrayOf(
            -20, -10, -10, -5, -5, -10, -10, -20,
            -10, 0, 0, 0, 0, 0, 0, -10,
            -10, 0, 5, 5, 5, 5, 0, -10,
            -5, 0, 5, 5, 5, 5, 0, -5,
            0, 0, 5, 5, 5, 5, 0, -5,
            -10, 5, 5, 5, 5, 5, 0, -10,
            -10, 0, 5, 0, 0, 0, 0, -10,
            -20, -10, -10, -5, -5, -10, -10, -20
        )
        private val PST_K = intArrayOf(
            -30, -40, -40, -50, -50, -40, -40, -30,
            -30, -40, -40, -50, -50, -40, -40, -30,
            -30, -40, -40, -50, -50, -40, -40, -30,
            -30, -40, -40, -50, -50, -40, -40, -30,
            -20, -30, -30, -40, -40, -30, -30, -20,
            -10, -20, -20, -20, -20, -20, -20, -10,
            20, 20, 0, 0, 0, 0, 20, 20,
            20, 30, 10, 0, 0, 10, 30, 20
        )

        fun sqName(i: Int): String = ('a' + i % 8).toString() + ('1' + i / 8).toString()

        val shared = ChessGame()
    }

    private class Undo(
        val m: Move,
        val captured: Int,
        val capSq: Int,
        val castle: Int,
        val ep: Int,
        val half: Int,
        val rf: Int,
        val rt: Int,
        val last: Move?
    )

    val b = IntArray(64)
    var white = true
    var castle = 15
    var ep = -1
    var half = 0
    var full = 1
    var vsComputer = true
    var humanWhite = true
    var level = 2
    var lastMove: Move? = null

    private val undoStack = ArrayList<Undo>()
    private val sanList = ArrayList<String>()
    private val spokenList = ArrayList<String>()

    init {
        reset()
    }

    @Synchronized
    fun reset() {
        for (i in 0 until 64) b[i] = 0
        val order = intArrayOf(4, 2, 3, 5, 6, 3, 2, 4)
        for (f in 0..7) {
            b[f] = order[f]
            b[8 + f] = 1
            b[48 + f] = -1
            b[56 + f] = -order[f]
        }
        white = true
        castle = 15
        ep = -1
        half = 0
        full = 1
        lastMove = null
        undoStack.clear()
        sanList.clear()
        spokenList.clear()
    }

    @Synchronized
    fun copy(): ChessGame {
        val g = ChessGame()
        for (i in 0 until 64) g.b[i] = b[i]
        g.white = white
        g.castle = castle
        g.ep = ep
        g.half = half
        g.full = full
        g.lastMove = lastMove
        g.sanList.addAll(sanList)
        return g
    }

    fun plies(): Int = undoStack.size

    fun lastSan(): String = if (sanList.isEmpty()) "" else sanList[sanList.size - 1]

    fun lastSpoken(): String = if (spokenList.isEmpty()) "" else spokenList[spokenList.size - 1]

    private fun attacked(sq: Int, byWhite: Boolean): Boolean {
        val f = sq % 8
        val r = sq / 8
        val sign = if (byWhite) 1 else -1
        val pr = if (byWhite) r - 1 else r + 1
        if (pr in 0..7) {
            for (df in intArrayOf(-1, 1)) {
                val pf = f + df
                if (pf in 0..7 && b[pr * 8 + pf] == sign) return true
            }
        }
        for (k in KN) {
            val nf = f + k[0]
            val nr = r + k[1]
            if (nf in 0..7 && nr in 0..7 && b[nr * 8 + nf] == sign * 2) return true
        }
        for (dr in -1..1) {
            for (df in -1..1) {
                if (dr == 0 && df == 0) continue
                val nf = f + df
                val nr = r + dr
                if (nf in 0..7 && nr in 0..7 && b[nr * 8 + nf] == sign * 6) return true
            }
        }
        for (d in 0..7) {
            var nf = f + DIRS[d][0]
            var nr = r + DIRS[d][1]
            while (nf in 0..7 && nr in 0..7) {
                val p = b[nr * 8 + nf]
                if (p != 0) {
                    if (p == sign * 5) return true
                    if (d < 4 && p == sign * 4) return true
                    if (d >= 4 && p == sign * 3) return true
                    break
                }
                nf += DIRS[d][0]
                nr += DIRS[d][1]
            }
        }
        return false
    }

    private fun findKing(side: Boolean): Int {
        val k = if (side) 6 else -6
        for (i in 0 until 64) if (b[i] == k) return i
        return -1
    }

    fun inCheck(side: Boolean): Boolean {
        val k = findKing(side)
        return k >= 0 && attacked(k, !side)
    }

    private fun addPawn(from: Int, to: Int, promo: Boolean, out: ArrayList<Move>) {
        if (promo) {
            out.add(Move(from, to, 5))
            out.add(Move(from, to, 4))
            out.add(Move(from, to, 3))
            out.add(Move(from, to, 2))
        } else {
            out.add(Move(from, to))
        }
    }

    private fun pseudo(): ArrayList<Move> {
        val out = ArrayList<Move>(48)
        for (q in 0 until 64) {
            val p = b[q]
            if (p == 0 || (p > 0) != white) continue
            val t = Math.abs(p)
            val f = q % 8
            val r = q / 8
            if (t == 1) {
                val d = if (white) 1 else -1
                val startRank = if (white) 1 else 6
                val promoRank = if (white) 7 else 0
                val nr = r + d
                if (nr in 0..7) {
                    if (b[nr * 8 + f] == 0) {
                        addPawn(q, nr * 8 + f, nr == promoRank, out)
                        if (r == startRank && b[(r + 2 * d) * 8 + f] == 0) out.add(Move(q, (r + 2 * d) * 8 + f))
                    }
                    for (df in intArrayOf(-1, 1)) {
                        val nf = f + df
                        if (nf !in 0..7) continue
                        val ts = nr * 8 + nf
                        val qq = b[ts]
                        if (qq != 0 && (qq > 0) != white) {
                            addPawn(q, ts, nr == promoRank, out)
                        } else if (ts == ep && qq == 0) {
                            out.add(Move(q, ts))
                        }
                    }
                }
            } else if (t == 2) {
                for (k in KN) {
                    val nf = f + k[0]
                    val nr = r + k[1]
                    if (nf in 0..7 && nr in 0..7) {
                        val dest = nr * 8 + nf
                        val qq = b[dest]
                        if (qq == 0 || (qq > 0) != white) out.add(Move(q, dest))
                    }
                }
            } else if (t == 6) {
                for (dr in -1..1) {
                    for (df in -1..1) {
                        if (dr == 0 && df == 0) continue
                        val nf = f + df
                        val nr = r + dr
                        if (nf in 0..7 && nr in 0..7) {
                            val dest = nr * 8 + nf
                            val qq = b[dest]
                            if (qq == 0 || (qq > 0) != white) out.add(Move(q, dest))
                        }
                    }
                }
                if (white && q == 4) {
                    if ((castle and 1) != 0 && b[5] == 0 && b[6] == 0 && b[7] == 4 &&
                        !attacked(4, false) && !attacked(5, false) && !attacked(6, false)
                    ) out.add(Move(4, 6))
                    if ((castle and 2) != 0 && b[1] == 0 && b[2] == 0 && b[3] == 0 && b[0] == 4 &&
                        !attacked(4, false) && !attacked(3, false) && !attacked(2, false)
                    ) out.add(Move(4, 2))
                }
                if (!white && q == 60) {
                    if ((castle and 4) != 0 && b[61] == 0 && b[62] == 0 && b[63] == -4 &&
                        !attacked(60, true) && !attacked(61, true) && !attacked(62, true)
                    ) out.add(Move(60, 62))
                    if ((castle and 8) != 0 && b[57] == 0 && b[58] == 0 && b[59] == 0 && b[56] == -4 &&
                        !attacked(60, true) && !attacked(59, true) && !attacked(58, true)
                    ) out.add(Move(60, 58))
                }
            } else {
                val first = if (t == 3) 4 else 0
                val last = if (t == 4) 3 else 7
                for (d in first..last) {
                    var nf = f + DIRS[d][0]
                    var nr = r + DIRS[d][1]
                    while (nf in 0..7 && nr in 0..7) {
                        val ts = nr * 8 + nf
                        val qq = b[ts]
                        if (qq == 0) {
                            out.add(Move(q, ts))
                        } else {
                            if ((qq > 0) != white) out.add(Move(q, ts))
                            break
                        }
                        nf += DIRS[d][0]
                        nr += DIRS[d][1]
                    }
                }
            }
        }
        return out
    }

    private fun make(m: Move): Undo {
        val p = b[m.from]
        var cap = b[m.to]
        var capSq = m.to
        val oldCastle = castle
        val oldEp = ep
        val oldHalf = half
        val oldLast = lastMove
        var rf = -1
        var rt = -1
        if (Math.abs(p) == 1 && m.to == ep && cap == 0 && m.from % 8 != m.to % 8) {
            capSq = if (p > 0) m.to - 8 else m.to + 8
            cap = b[capSq]
            b[capSq] = 0
        }
        b[m.to] = if (m.promo != 0) (if (p > 0) m.promo else -m.promo) else p
        b[m.from] = 0
        if (Math.abs(p) == 6 && Math.abs(m.to - m.from) == 2) {
            if (m.to > m.from) {
                rf = m.from + 3
                rt = m.from + 1
            } else {
                rf = m.from - 4
                rt = m.from - 1
            }
            b[rt] = b[rf]
            b[rf] = 0
        }
        if (Math.abs(p) == 6) castle = castle and (if (p > 0) 3 else 12).inv()
        for (x in intArrayOf(m.from, m.to)) {
            when (x) {
                0 -> castle = castle and 2.inv()
                7 -> castle = castle and 1.inv()
                56 -> castle = castle and 8.inv()
                63 -> castle = castle and 4.inv()
            }
        }
        ep = if (Math.abs(p) == 1 && Math.abs(m.to - m.from) == 16) (m.from + m.to) / 2 else -1
        half = if (Math.abs(p) == 1 || cap != 0) 0 else half + 1
        if (!white) full++
        white = !white
        return Undo(m, cap, capSq, oldCastle, oldEp, oldHalf, rf, rt, oldLast)
    }

    private fun unmake(u: Undo) {
        val m = u.m
        white = !white
        if (!white) full--
        val p = if (m.promo != 0) (if (b[m.to] > 0) 1 else -1) else b[m.to]
        b[m.to] = 0
        b[m.from] = p
        if (u.captured != 0) b[u.capSq] = u.captured
        if (u.rf >= 0) {
            b[u.rf] = b[u.rt]
            b[u.rt] = 0
        }
        castle = u.castle
        ep = u.ep
        half = u.half
        lastMove = u.last
    }

    @Synchronized
    fun legalMoves(): List<Move> {
        val out = ArrayList<Move>()
        val mover = white
        for (m in pseudo()) {
            val u = make(m)
            if (!inCheck(mover)) out.add(m)
            unmake(u)
        }
        return out
    }

    private fun insufficient(): Boolean {
        var minors = 0
        for (i in 0 until 64) {
            val t = Math.abs(b[i])
            if (t == 0 || t == 6) continue
            if (t == 2 || t == 3) minors++ else return false
        }
        return minors <= 1
    }

    @Synchronized
    fun status(): String {
        val moves = legalMoves()
        if (moves.isEmpty()) {
            return if (inCheck(white)) {
                if (white) "Checkmate. Black wins." else "Checkmate. White wins."
            } else {
                "Stalemate. It is a draw."
            }
        }
        if (half >= 100) return "Draw by the fifty move rule."
        if (insufficient()) return "Draw. There is not enough material to checkmate."
        if (inCheck(white)) return "Check."
        return ""
    }

    fun isOver(): Boolean {
        val s = status()
        return s.isNotEmpty() && s != "Check."
    }

    @Synchronized
    fun sanOf(m: Move): String {
        val legal = legalMoves()
        return san(m, legal)
    }

    private fun san(m: Move, legal: List<Move>): String {
        val p = b[m.from]
        val t = Math.abs(p)
        val sb = StringBuilder()
        if (t == 6 && Math.abs(m.to - m.from) == 2) {
            sb.append(if (m.to > m.from) "O-O" else "O-O-O")
        } else {
            val capture = b[m.to] != 0 || (t == 1 && m.to == ep && m.from % 8 != m.to % 8)
            if (t == 1) {
                if (capture) sb.append('a' + m.from % 8).append('x')
            } else {
                sb.append("  NBRQK"[t])
                var any = false
                var fileClash = false
                var rankClash = false
                for (o in legal) {
                    if (o != m && o.to == m.to && b[o.from] == p && o.from != m.from) {
                        any = true
                        if (o.from % 8 == m.from % 8) fileClash = true
                        if (o.from / 8 == m.from / 8) rankClash = true
                    }
                }
                if (any) {
                    if (!fileClash) sb.append('a' + m.from % 8)
                    else if (!rankClash) sb.append('1' + m.from / 8)
                    else sb.append(sqName(m.from))
                }
                if (capture) sb.append('x')
            }
            sb.append(sqName(m.to))
            if (m.promo != 0) sb.append('=').append("  NBRQK"[m.promo])
        }
        val u = make(m)
        if (inCheck(white)) sb.append(if (legalMoves().isEmpty()) '#' else '+')
        unmake(u)
        return sb.toString()
    }

    private fun describe(m: Move, s: String): String {
        val suffix = if (s.endsWith("#")) ", checkmate" else if (s.endsWith("+")) ", check" else ""
        if (s.startsWith("O-O-O")) return "castles queenside$suffix"
        if (s.startsWith("O-O")) return "castles kingside$suffix"
        val p = b[m.from]
        val names = arrayOf("", "pawn", "knight", "bishop", "rook", "queen", "king")
        val capture = b[m.to] != 0 || (Math.abs(p) == 1 && m.to == ep && m.from % 8 != m.to % 8)
        var d = names[Math.abs(p)] + (if (capture) " takes " else " to ") + sqName(m.to)
        if (m.promo != 0) d += ", promoting to " + names[m.promo]
        return d + suffix
    }

    @Synchronized
    fun play(m: Move): Boolean {
        val legal = legalMoves()
        val match = legal.firstOrNull { it == m } ?: return false
        val s = san(match, legal)
        val spoken = describe(match, s)
        val u = make(match)
        undoStack.add(u)
        sanList.add(s)
        spokenList.add(spoken)
        lastMove = match
        return true
    }

    @Synchronized
    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        val u = undoStack.removeAt(undoStack.size - 1)
        unmake(u)
        if (sanList.isNotEmpty()) sanList.removeAt(sanList.size - 1)
        if (spokenList.isNotEmpty()) spokenList.removeAt(spokenList.size - 1)
        return true
    }

    @Synchronized
    fun parseMove(text: String): Move? {
        val legal = legalMoves()
        val low = text.lowercase().trim()
        val tight = low.replace(" ", "")
        if (low.contains("castle") || tight.startsWith("o-o") || tight.startsWith("0-0")) {
            val queen = low.contains("queen") || low.contains("long") || tight.startsWith("o-o-o") || tight.startsWith("0-0-0")
            val king = if (white) 6 else -6
            return legal.firstOrNull { b[it.from] == king && Math.abs(it.to - it.from) == 2 && (it.to < it.from) == queen }
        }
        var s = low
        val nums = mapOf("one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5", "six" to "6", "seven" to "7", "eight" to "8")
        for ((k, v) in nums) s = s.replace(Regex("\\b$k\\b"), v)
        s = s.replace(Regex("\\bknight\\b"), "N").replace(Regex("\\bbishop\\b"), "B")
            .replace(Regex("\\brook\\b"), "R").replace(Regex("\\bqueen\\b"), "Q")
            .replace(Regex("\\bking\\b"), "K").replace(Regex("\\bpawn\\b"), " ")
        s = s.replace(Regex("\\b(to|takes|take|captures|capture|moves|move|plays|play|the|on|at|promote|promotes|promoting)\\b"), " ")
        val c = s.replace(Regex("[^A-Za-z0-9]"), "")
        val u = Regex("^([a-h][1-8])([a-h][1-8])([qrbn]?)$").find(c.lowercase())
        if (u != null) {
            val from = squareOf(u.groupValues[1])
            val to = squareOf(u.groupValues[2])
            val pr = when (u.groupValues[3]) {
                "r" -> 4
                "b" -> 3
                "n" -> 2
                else -> 5
            }
            val hits = legal.filter { it.from == from && it.to == to && (it.promo == 0 || it.promo == pr) }
            return if (hits.size == 1) hits[0] else null
        }
        val hits = legal.filter { norm(san(it, legal)) == c }
        return if (hits.size == 1) hits[0] else null
    }

    private fun norm(s: String): String {
        return s.replace("x", "").replace("+", "").replace("#", "").replace("=", "")
    }

    private fun squareOf(n: String): Int = (n[0] - 'a') + 8 * (n[1] - '1')

    fun fen(): String {
        val sb = StringBuilder()
        for (r in 7 downTo 0) {
            var empty = 0
            for (f in 0..7) {
                val p = b[r * 8 + f]
                if (p == 0) {
                    empty++
                } else {
                    if (empty > 0) sb.append(empty)
                    empty = 0
                    val ch = "pnbrqk"[Math.abs(p) - 1]
                    sb.append(if (p > 0) ch.uppercaseChar() else ch)
                }
            }
            if (empty > 0) sb.append(empty)
            if (r > 0) sb.append('/')
        }
        sb.append(if (white) " w " else " b ")
        var c = ""
        if ((castle and 1) != 0) c += "K"
        if ((castle and 2) != 0) c += "Q"
        if ((castle and 4) != 0) c += "k"
        if ((castle and 8) != 0) c += "q"
        sb.append(if (c.isEmpty()) "-" else c)
        sb.append(' ').append(if (ep >= 0) sqName(ep) else "-")
        sb.append(' ').append(half).append(' ').append(full)
        return sb.toString()
    }

    fun movesText(): String {
        val sb = StringBuilder()
        for (i in sanList.indices) {
            if (i % 2 == 0) sb.append(i / 2 + 1).append(". ")
            sb.append(sanList[i]).append(' ')
        }
        return sb.toString().trim()
    }

    private fun evaluate(): Int {
        var s = 0
        for (sq in 0 until 64) {
            val p = b[sq]
            if (p == 0) continue
            val t = Math.abs(p)
            val rank = sq / 8
            val file = sq % 8
            val idx = if (p > 0) (7 - rank) * 8 + file else rank * 8 + file
            val table = when (t) {
                1 -> PST_P
                2 -> PST_N
                3 -> PST_B
                4 -> PST_R
                5 -> PST_Q
                else -> PST_K
            }
            val v = VALUE[t] + table[idx]
            s += if (p > 0) v else -v
        }
        return if (white) s else -s
    }

    private fun order(moves: List<Move>): List<Move> {
        return moves.sortedByDescending { m ->
            var s = 0
            val victim = Math.abs(b[m.to])
            if (victim != 0) s += VALUE[victim] * 10 - VALUE[Math.abs(b[m.from])]
            if (m.promo != 0) s += 800
            s
        }
    }

    private fun negamax(depth: Int, alpha0: Int, beta: Int, ply: Int): Int {
        if (depth == 0) return evaluate()
        val moves = legalMoves()
        if (moves.isEmpty()) return if (inCheck(white)) -100000 + ply else 0
        var alpha = alpha0
        for (m in order(moves)) {
            val u = make(m)
            val sc = -negamax(depth - 1, -beta, -alpha, ply + 1)
            unmake(u)
            if (sc >= beta) return beta
            if (sc > alpha) alpha = sc
        }
        return alpha
    }

    fun bestWithScore(depth: Int, randomTop: Boolean = false): Pair<Move?, Int> {
        val g = copy()
        val moves = g.legalMoves()
        if (moves.isEmpty()) return Pair(null, 0)
        var best: Move? = null
        var alpha = -1000000
        val scored = ArrayList<Pair<Move, Int>>()
        for (m in g.order(moves)) {
            val u = g.make(m)
            val sc = if (randomTop) -g.negamax(depth - 1, -1000000, 1000000, 1) else -g.negamax(depth - 1, -1000000, -alpha, 1)
            g.unmake(u)
            scored.add(Pair(m, sc))
            if (sc > alpha || best == null) {
                alpha = sc
                best = m
            }
        }
        if (randomTop) {
            val top = scored.sortedByDescending { it.second }.take(3)
            val pick = top[(Math.random() * top.size).toInt()]
            return Pair(pick.first, pick.second)
        }
        return Pair(best, alpha)
    }

    fun bestMove(lv: Int): Move? {
        return when (lv) {
            1 -> bestWithScore(1, true).first
            2 -> bestWithScore(2).first
            else -> bestWithScore(3).first
        }
    }

    private fun materialText(): String {
        var w = 0
        var bl = 0
        val pts = intArrayOf(0, 1, 3, 3, 5, 9, 0)
        for (i in 0 until 64) {
            val p = b[i]
            if (p > 0) w += pts[p] else if (p < 0) bl += pts[-p]
        }
        return "White $w points, Black $bl points"
    }

    private fun scoreText(cp: Int): String {
        val whitePov = if (white) cp else -cp
        if (whitePov > 90000) return "White has a forced checkmate"
        if (whitePov < -90000) return "Black has a forced checkmate"
        val pawns = Math.abs(whitePov) / 100.0
        if (pawns < 0.2) return "the position is about equal"
        val side = if (whitePov > 0) "White" else "Black"
        return side + " is ahead by about " + String.format(java.util.Locale.US, "%.1f", pawns) + " pawns"
    }

    fun coachContext(): String {
        val g = copy()
        val sb = StringBuilder()
        sb.append("Position (FEN): ").append(g.fen()).append("\n")
        sb.append(if (g.white) "White" else "Black").append(" to move.\n")
        if (g.sanList.isNotEmpty()) sb.append("Moves so far: ").append(g.movesText()).append("\n")
        sb.append("Material: ").append(g.materialText()).append("\n")
        val st = g.status()
        if (st.isNotEmpty()) sb.append("Status: ").append(st).append("\n")
        val legal = g.legalMoves()
        if (legal.isEmpty()) return sb.toString()
        val sans = ArrayList<String>()
        for (m in legal) sans.add(g.san(m, legal))
        sb.append("Legal moves: ").append(sans.joinToString(" ")).append("\n")
        val r = g.bestWithScore(3)
        val bm = r.first
        if (bm != null) {
            sb.append("Engine best move: ").append(g.san(bm, legal)).append(". Evaluation: ").append(g.scoreText(r.second)).append(".\n")
        }
        return sb.toString()
    }
}
