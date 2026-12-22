package okay.desk.bench

import java.nio.file.{Files, Path}
import okay.desk.*
import okay.effects.json.Json
import scala.jdk.CollectionConverters.*

/**
 * THE OLD READER'S CHOICES AS THE NEW HOST'S TRAINING TEXTS (okay-weft specs/organs.md §10, E1b): the records of a
 * `FrameBench` run (`FRAME_RECORDS`) over `questions` become `FrameTrain`'s texts. The frame written is the OLD
 * READER'S, right or wrong: the questions' gold programs are not read. A reading that does not run is left out.
 * `sbt "bench/runMain okay.desk.bench.FrameDistil <records.jsonl> <questions.jsonl> <out.jsonl> [gold]"`
 */
object FrameDistil:
  def main(args: Array[String]): Unit =
    val Array(records, questions, out) = args.take(3)
    // `gold`: the same questions with their gold frames, the labelled arm, trained the same way
    val gold = args.lift(3).contains("gold")
    // the same keys as `FrameBench.taught` gave the records
    val byKey = TeacherBench.load(Path.of(questions)).zipWithIndex.map((p, i) => s"${p.seed}-$i" -> p).toMap
    val lines = Files.readAllLines(Path.of(records)).asScala.toVector.filter(_.trim.nonEmpty)
    val texts = lines.flatMap { l =>
      val j = Json.fromText(l)
      for
        key <- j.field("key").collect { case Json.Str(s) => s }
        frame <- j.field("frame").collect { case Json.Str(s) => s.split(" \\| ").toVector }
        p <- byKey.get(key)
        tables = Teacher.point(p.seed)._1
        lines <- if gold then Query.parse(p.program).toOption.flatMap(Frame.of(_, tables)) else Some(frame)
        if Frame.query(lines, tables).flatMap(Exact.run(tables, _)).isRight
      // the teacher's own tables, written out: a bare seed would draw a domain table instead
      yield Json.obj("source" -> Json.Str("distil"), "question" -> Json.Str(p.question),
        "lines" -> Json.Arr(lines.map(Json.Str(_))),
        // written out as FrameData writes the grammar's: the name, then the rows with tabs
        "tables" -> Json.Arr(tables.values.toVector.map(t => Json.Str(t.name + "\n" +
          (t.columns +: t.rows.map(_.map(_.text))).map(_.mkString("\t")).mkString("\n"))))).render
    }
    Files.write(Path.of(out), texts.asJava)
    println(s"${texts.size} of ${lines.size} readings written to $out")
