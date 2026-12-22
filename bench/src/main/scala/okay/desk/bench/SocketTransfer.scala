package okay.desk.bench

import mlx.llm.{Chat, Model, Models}
import okay.desk.*
import okay.desk.skill.*

/**
 * E1 OF okay-weft specs/organs.md §4, CORE AND SOCKET: is a reader moved to a new host by a socket alone?
 *
 * The readers by constructor (Readers' parts: kind, fn, where, group, order, limit, select) are linear probes on the
 * residual after layer L, read where the model decides the shape (Probes.prefixes "shape"). Host A (Qwen3-0.6B)
 * trains them on every training pair: they are the CORE. On host B (Qwen3-1.7B), with N labelled pairs:
 *   direct     the probes trained again on B's states (the baseline: no core kept)
 *   align N    a linear socket B → A by ridge regression on N questions, no labels: A's states are its targets;
 *              A's probes read B's states through it
 *   align all  the same socket fitted on every training question, unlabelled (questions cost nothing, labels do)
 * Measured on held-out pairs: accuracy per part and whole; and calibrated — a margin bar per part chosen on a
 * calibration half so that wrong ≤ ε among the answered, then right / asked / wrong on the other half (does the bar
 * chosen on one half hold on the other).
 *
 * `sbt "bench/runMain okay.desk.bench.SocketTransfer"`; env: E1_A, E1_B (repositories), E1_LA, E1_LB (layers),
 * E1_TRAIN, E1_TEST (pairs), E1_EPS.
 */
object SocketTransfer:
  import Probes.*

  val partNames = Vector("kind", "fn", "where", "group", "order", "limit", "select")
  def partsOf(shape: String): Vector[String] =
    val kind = if shape == "absent" || shape.startsWith("closure") then shape else "rows"
    kind +: Vector(1, 2, 3, 4, 5, 7).map(Readers.part(shape, _))

  private def env(k: String, d: String) = sys.env.getOrElse(k, d)

  /** the "shape" state of every pair at layer `layer`, and its parts */
  def states(repo: String, layer: Int, pairs: Vector[Pairs.Pair], key: String): Vector[(Array[Float], Vector[String])] =
    // kept on disk (E1_CACHE): reading the states is the hour; the probes and sockets are seconds
    val file = java.nio.file.Path.of(env("E1_CACHE", sys.props("user.home") + "/work/my/okay-desk-private/e1/states"),
      s"${repo.replace('/', '_')}-L$layer-$key.bin")
    if java.nio.file.Files.exists(file) then
      val in = java.io.DataInputStream(java.io.BufferedInputStream(java.nio.file.Files.newInputStream(file)))
      try
        val n = in.readInt(); val d = in.readInt()
        val out = Vector.fill(n)((Array.fill(d)(in.readFloat()), Vector.fill(partNames.size)(in.readUTF())))
        println(s"$repo layer $layer: ${out.size} states from $file"); out
      finally in.close()
    else
      val out = readStates(repo, layer, pairs)
      java.nio.file.Files.createDirectories(file.getParent)
      val o = java.io.DataOutputStream(java.io.BufferedOutputStream(java.nio.file.Files.newOutputStream(file)))
      try
        o.writeInt(out.size); o.writeInt(out.head._1.length)
        for (x, ys) <- out do { x.foreach(o.writeFloat); ys.foreach(o.writeUTF) }
      finally o.close()
      out

  def readStates(repo: String, layer: Int, pairs: Vector[Pairs.Pair]): Vector[(Array[Float], Vector[String])] =
    val dir = Models.snapshot(repo).getOrElse(sys.error(s"$repo not in the cache"))
    val chat = Chat.load(dir); val model = Model.load(dir, mapped = true)
    val reading = MlxReading(chat, model, layer)
    val shapePrefix = prefixes.find(_._1 == "shape").get._2
    val t0 = System.nanoTime()
    val out = pairs.flatMap { p =>
      slots(p.program).map { sl =>
        val pr = Read.run(prompted[Read](p), reading)
        val ids = pr.ids ++ chat.tokenizer.encode(shapePrefix(sl.table))
        (reading.statesAt(ids, Seq(layer), Vector(ids.length - 1))(layer).head, partsOf(sl.shape))
      }
    }
    println(f"$repo layer $layer: ${out.size} states, d=${out.head._1.length}, ${(System.nanoTime() - t0) / 1e9}%.0f s")
    model.close(); out

  /** standardized as LayerProbes does: per dimension, clipped, scaled to a norm near 8 */
  final class Z(xs: Vector[Array[Float]]):
    val d = xs.head.length
    val mean = Array.tabulate(d)(i => xs.map(_(i)).sum / xs.size)
    val std = Array.tabulate(d)(i =>
      math.max(math.sqrt(xs.map(x => (x(i) - mean(i)) * (x(i) - mean(i))).sum / xs.size), 1e-3).toFloat)
    val scale = 8f / math.sqrt(d).toFloat
    def apply(x: Array[Float]): Array[Float] =
      Array.tabulate(d)(i => math.max(-4f, math.min(4f, (x(i) - mean(i)) / std(i))) * scale)

  /** a probe per part */
  final class Core(train: Vector[(Array[Float], Vector[String])], from: Option[(Core, Array[Array[Double]])] = None):
    /** from (core, M): each probe starts as the old core's composed with the socket M (d_new × d_old): w' = M w */
    val probes: IndexedSeq[Softmax] = partNames.indices.map { k =>
      from match
        case None =>
          val p = Softmax(train.map(_._2(k)).distinct.sorted, train.head._1.length)
          p.train(train.map((x, ys) => (x, ys(k))), steps = 300, lr = 0.05f); p
        case Some((old, m)) =>
          val o = old.probes(k); val p = Softmax(o.classes, m.length)
          for c <- o.classes.indices do
            p.b(c) = o.b(c)
            for i <- m.indices do
              var s = 0.0; var j = 0
              while j < o.w(c).length do { s += m(i)(j) * o.w(c)(j); j += 1 }
              p.w(c)(i) = s.toFloat
          p.train(train.map((x, ys) => (x, ys(k))), steps = env("E1_WARM_STEPS", "100").toInt, lr = 0.05f); p
    }
    /** per part: the class read and its margin (top probability minus the second) */
    def read(x: Array[Float]): Vector[(String, Double)] = probes.toVector.map { p =>
      val s = p.scores(x); val m = s.max; val e = s.map(v => math.exp((v - m).toDouble)); val z = e.sum
      val ps = e.map(_ / z).sorted.reverse
      (p.predict(x), ps(0) - ps.lift(1).getOrElse(0.0))
    }

  /** ridge regression in the dual (N < d): f(x) = (x·Xᵀ) (XXᵀ + λI)⁻¹ Y */
  final class Ridge(xs: Vector[Array[Float]], ys: Vector[Array[Float]], lambda: Double):
    private val n = xs.size
    private def dot(a: Array[Float], b: Array[Float]) =
      var s = 0.0; var i = 0; while i < a.length do { s += a(i) * b(i); i += 1 }; s
    private val alpha: Array[Array[Double]] =
      val k = Array.tabulate(n, n)((i, j) => dot(xs(i), xs(j)) + (if i == j then lambda else 0.0))
      val l = cholesky(k)
      val dy = ys.head.length
      val a = Array.ofDim[Double](n, dy)
      for c <- 0 until dy do
        val b = Array.tabulate(n)(i => ys(i)(c).toDouble)
        val s = solve(l, b)
        for i <- 0 until n do a(i)(c) = s(i)
      a
    /** the map as a matrix: f(x) = x · M, M = Xᵀ α (d_in × d_out) */
    def matrix: Array[Array[Double]] =
      val din = xs.head.length; val dout = alpha.head.length
      Array.tabulate(din) { i => val r = new Array[Double](dout); var k = 0
        while k < n do
          val v = xs(k)(i); var c = 0; while c < dout do { r(c) += v * alpha(k)(c); c += 1 }; k += 1
        r }
    def apply(x: Array[Float]): Array[Float] =
      val kx = xs.map(dot(x, _))
      Array.tabulate(alpha.head.length) { c =>
        var s = 0.0; var i = 0; while i < n do { s += kx(i) * alpha(i)(c); i += 1 }; s.toFloat }

  def cholesky(a: Array[Array[Double]]): Array[Array[Double]] =
    val n = a.length; val l = Array.ofDim[Double](n, n)
    for i <- 0 until n; j <- 0 to i do
      var s = a(i)(j); var k = 0
      while k < j do { s -= l(i)(k) * l(j)(k); k += 1 }
      l(i)(j) = if i == j then math.sqrt(math.max(s, 1e-12)) else s / l(j)(j)
    l
  def solve(l: Array[Array[Double]], b: Array[Double]): Array[Double] =
    val n = b.length; val y = new Array[Double](n); val x = new Array[Double](n)
    for i <- 0 until n do
      var s = b(i); var k = 0; while k < i do { s -= l(i)(k) * y(k); k += 1 }; y(i) = s / l(i)(i)
    for i <- (n - 1) to 0 by -1 do
      var s = y(i); var k = i + 1; while k < n do { s -= l(k)(i) * x(k); k += 1 }; x(i) = s / l(i)(i)
    x

  final case class Score(acc: Vector[Double], whole: Double, right: Int, asked: Int, wrong: Int, bars: Vector[Double])

  /** accuracy on all of `test`; the bars per part chosen on its first half (wrong ≤ eps among the answered),
   * counted on the second half */
  def score(readOf: Array[Float] => Vector[(String, Double)], test: Vector[(Array[Float], Vector[String])],
      eps: Double): Score =
    val reads = test.map((x, ys) => (readOf(x), ys))
    val acc = partNames.indices.toVector.map(k => reads.count((r, ys) => r(k)._1 == ys(k)) * 100.0 / reads.size)
    val whole = reads.count((r, ys) => r.map(_._1) == ys) * 100.0 / reads.size
    val (cal, held) = reads.splitAt(reads.size / 2)
    val bars = partNames.indices.toVector.map { k =>
      val byMargin = cal.map((r, ys) => (r(k)._2, r(k)._1 == ys(k))).sortBy(-_._1)
      // the lowest bar at which the answered (margin ≥ bar) are wrong at most eps
      var best = 1.01; var wrong = 0; var i = 0
      while i < byMargin.size do
        if !byMargin(i)._2 then wrong += 1
        if wrong.toDouble / (i + 1) <= eps then best = byMargin(i)._1
        i += 1
      best
    }
    var right = 0; var asked = 0; var wrong = 0
    for (r, ys) <- held; k <- partNames.indices do
      if r(k)._2 < bars(k) then asked += 1 else if r(k)._1 == ys(k) then right += 1 else wrong += 1
    Score(acc, whole, right, asked, wrong, bars)

  def show(name: String, s: Score): Unit =
    val parts = partNames.zip(s.acc).map((n, a) => f"$n ${a}%5.1f").mkString("  ")
    val n = s.right + s.asked + s.wrong
    println(f"$name%-14s whole ${s.whole}%5.1f%%  $parts  | calibrated: right ${s.right}%4d  asked ${s.asked}%4d  " +
      f"wrong ${s.wrong}%3d (${s.wrong * 100.0 / math.max(1, s.right + s.wrong)}%4.1f%% of answered, of $n)")

  /** the teacher's pairs over the tables they were written for (`TEACH_DOMAINS` as when they were made): a pair whose
   * program names a table that is not there stops the run — a prompt over other tables would measure nothing */
  def taught(path: String): Vector[Pairs.Pair] =
    TeacherBench.load(java.nio.file.Path.of(path)).map { t =>
      val tables = Teacher.point(t.seed)._1
      val named = slots(t.program).map(_.table).filter(n => n != "-" && n != "edges")
      require(named.forall(tables.contains),
        s"seed ${t.seed}: the program reads ${named.mkString}, the tables are ${tables.keys.mkString(", ")}" +
          " (set TEACH_DOMAINS=1 as the pairs were made?)")
      Pairs.Pair(tables, t.question, t.program)
    }

  def main(args: Array[String]): Unit =
    val repoA = env("E1_A", "mlx-community/Qwen3-0.6B-4bit"); val repoB = env("E1_B", "mlx-community/Qwen3-1.7B-4bit")
    val la = env("E1_LA", "16").toInt; val lb = env("E1_LB", "16").toInt
    val eps = env("E1_EPS", "0.05").toDouble
    // E1_TRAIN_NATURAL: the teacher's natural pairs (data-teacher/pairs.jsonl, seeds apart from the test's) as the training
    val trainNatural = sys.env.get("E1_TRAIN_NATURAL")
    val train = trainNatural.fold(Pairs.many(42, env("E1_TRAIN", "1200").toInt))(p =>
      scala.util.Random(12).shuffle(taught(p)))
    val trainKey = if trainNatural.isDefined then "teacher" else "train"
    // E1_NATURAL: the teacher's natural pairs (calib/pairs.jsonl: four languages, never trained) as the test
    val natural = sys.env.get("E1_NATURAL")
    val test = natural.fold(Pairs.many(43, env("E1_TEST", "600").toInt))(p =>
      // shuffled once: the file is grouped by seed, and the calibration takes the first half
      scala.util.Random(11).shuffle(taught(p)))
    val testKey = if natural.isDefined then "natural" else "test"
    println(s"E1 core and socket: A=$repoA@$la B=$repoB@$lb; ${train.size} train, ${test.size} test pairs; eps $eps")
    val aTrain = states(repoA, la, train, trainKey); val aTest = states(repoA, la, test, testKey)
    val bTrain = states(repoB, lb, train, trainKey); val bTest = states(repoB, lb, test, testKey)
    require(aTrain.map(_._2) == bTrain.map(_._2) && aTest.map(_._2) == bTest.map(_._2),
      "the hosts read different pairs")
    val za = Z(aTrain.map(_._1)); val zb = Z(bTrain.map(_._1))
    val aTr = aTrain.map((x, y) => (za(x), y)); val aTe = aTest.map((x, y) => (za(x), y))
    val bTr = bTrain.map((x, y) => (zb(x), y)); val bTe = bTest.map((x, y) => (zb(x), y))
    val classes = partNames.indices.map(k => aTr.map(_._2(k)).distinct.size)
    println(s"classes per part: ${partNames.zip(classes).map((n, c) => s"$n $c").mkString(", ")}")

    val core = Core(aTr)
    show("A on A (core)", score(core.read, aTe, eps))
    show("B direct all", score(Core(bTr).read, bTe, eps))
    // E1_POOL: the test's first half is a pool of UNLABELLED questions of the test's own distribution, the second half
    // is read; the socket is fitted on the training questions alone, or with the pool too, at each λ of E1_LAMBDAS
    if sys.env.contains("E1_POOL") then
      val half = bTe.size / 2
      val (aPool, aEval) = aTe.splitAt(half); val (bPool, bEval) = bTe.splitAt(half)
      println(s"pool ${bPool.size} unlabelled, read ${bEval.size}")
      show("A on A (core)", score(core.read, aEval, eps))
      show("B direct all", score(Core(bTr).read, bEval, eps))
      for l <- env("E1_LAMBDAS", "1,10,100,1000").split(",").map(_.toDouble) do
        for (name, bx, ax) <- Seq(("train", bTr.map(_._1), aTr.map(_._1)),
            ("train+pool", bTr.map(_._1) ++ bPool.map(_._1), aTr.map(_._1) ++ aPool.map(_._1))) do
          val s = Ridge(bx, ax, l)
          // label-free: how well the socket predicts A's states for the pool's questions (unlabelled)
          val err = bPool.zip(aPool).map { case ((xb, _), (xa, _)) =>
            val p = s(xb); var e = 0.0; var i = 0; while i < p.length do { e += (p(i) - xa(i)) * (p(i) - xa(i)); i += 1 }
            e / xa.map(v => v * v).sum }.sum / bPool.size
          println(f"socket $name λ$l%.0f: relative error on the pool ${err}%.3f")
          show(f"align $name λ$l%.0f", score(x => core.read(s(x)), bEval, eps))
          show(f"warm $name λ$l%.0f", score(Core(bTr, Some((core, s.matrix))).read, bEval, eps))
      return
    val lambda = env("E1_LAMBDA", "1.0").toDouble
    val alignAll = Ridge(bTr.map(_._1), aTr.map(_._1), lambda)
    show("B align all", score(x => core.read(alignAll(x)), bTe, eps))
    val alignAllM = alignAll.matrix
    show("B warm all", score(Core(bTr, Some((core, alignAllM))).read, bTe, eps))
    val rnd = scala.util.Random(env("E1_SEED", "7").toLong)
    for n <- Seq(25, 50, 100, 200, 400) if n < bTr.size do
      val idx = rnd.shuffle(bTr.indices.toVector).take(n)
      show(s"B direct $n", score(Core(idx.map(bTr)).read, bTe, eps))
      val align = Ridge(idx.map(i => bTr(i)._1), idx.map(i => aTr(i)._1), lambda)
      show(s"B align $n", score(x => core.read(align(x)), bTe, eps))
      // warm: the socket from every question (unlabelled), then the n labels train the composed probes
      show(s"B warm $n", score(Core(idx.map(bTr), Some((core, alignAllM))).read, bTe, eps))
