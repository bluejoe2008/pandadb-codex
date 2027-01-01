package pandadb.plugins.chemistry

import java.awt.Color
import java.io.{ByteArrayOutputStream, StringReader}
import java.nio.charset.StandardCharsets.UTF_8
import javax.imageio.ImageIO
import org.openscience.cdk.depict.DepictionGenerator
import org.openscience.cdk.exception.CDKException
import org.openscience.cdk.interfaces.{IAtom, IAtomContainer, IBond}
import org.openscience.cdk.io.MDLV2000Reader
import org.openscience.cdk.silent.SilentChemObjectBuilder
import org.openscience.cdk.smarts.SmartsPattern
import org.openscience.cdk.smiles.{SmilesGenerator, SmilesParser}
import org.openscience.cdk.tools.CDKHydrogenAdder
import org.openscience.cdk.tools.manipulator.AtomContainerManipulator
import pandadb.spi.*
import scala.util.Using

final class ChemistryPlugin extends PluginProvider:
  override val id = "chemistry"
  override val previewImages = Vector(PropertyPreviewImage(StructureType.name, "summary", StructureType.renderPng))
  override def open(settings: PluginSettings): Plugin =
    require(settings.options.isEmpty, "the chemistry plugin has no options")
    new Plugin:
      override val propertyTypes = Vector(StructureType)
      override val relationships = Vector(ChemicalSubstructure)

private object StructureType extends PropertyType:
  override val id = "chem.structure"
  override val name = "CHEM"
  override val description = "保存分子结构。支持 SMILES、V2000 Molfile 或原子及化学键映射，按 SMARTS 查找子结构。"
  override val codecVersion = 1
  private val builder = SilentChemObjectBuilder.getInstance()
  private val maxAtoms = 512
  private val molfileExample = """'Methanol
                                 |  PandaDB
                                 |
                                 |  2  1  0  0  0  0  0  0  0  0999 V2000
                                 |    0.0000    0.0000    0.0000 C   0  0  0  0  0  0  0  0  0  0  0  0
                                 |    1.0000    0.0000    0.0000 O   0  0  0  0  0  0  0  0  0  0  0  0
                                 |  1  2  1  0  0  0  0
                                 |M  END
                                 |'""".stripMargin

  override val constructors = Vector(
    PropertyConstructor("smiles", Vector(Vector("STRING")), "'CCO'",
      (args, _) => encoded(parse(args.head.asInstanceOf[String]))),
    PropertyConstructor("molfile", Vector(Vector("STRING")), molfileExample,
      (args, _) => encoded(readMolfile(args.head.asInstanceOf[String]))),
    PropertyConstructor("molecule", Vector(Vector("MAP")),
      "{atoms: ['C', 'O'], bonds: [{from: 0, to: 1, order: 1}]}",
      (args, _) => encoded(readMap(args.head.asInstanceOf[Map[String, Any]])))
  )

  private def read[A](format: String)(load: => A): A =
    try load
    catch
      case ex: (CDKException | java.io.IOException) => throw IllegalArgumentException(s"invalid $format", ex)

  private def parse(text: String): IAtomContainer =
    require(text.nonEmpty && text.length <= 8192 && !text.exists(_.isWhitespace),
      "SMILES must contain a single structure of at most 8192 characters")
    read("SMILES")(new SmilesParser(builder).parseSmiles(text))

  private def encoded(structure: IAtomContainer): TypedValue =
    require(structure.getAtomCount > 0 && structure.getAtomCount <= maxAtoms,
      s"chemical structures require 1 to $maxAtoms atoms")
    val smiles = read("chemical structure")(SmilesGenerator.isomeric().create(structure))
    TypedValue(id, codecVersion, smiles.getBytes(UTF_8))

  private def addHydrogens(value: IAtomContainer): IAtomContainer =
    read("chemical structure") {
      AtomContainerManipulator.percieveAtomTypesAndConfigureAtoms(value)
      CDKHydrogenAdder.getInstance(builder).addImplicitHydrogens(value)
      value
    }

  private def readMolfile(text: String): IAtomContainer =
    require(text.nonEmpty && text.length <= 131072 && text.linesIterator.take(4).exists(_.contains("V2000")) &&
      !text.contains("$$$$"), "CHEM.molfile() expects a single V2000 record")
    val structure = read("Molfile") {
      Using.resource(new MDLV2000Reader(new StringReader(text))) { reader =>
        reader.read(builder.newAtomContainer())
      }
    }
    require(structure != null && structure.getAtomCount > 0 && structure.getAtomCount <= maxAtoms,
      s"chemical structures require 1 to $maxAtoms atoms")
    addHydrogens(structure)

  private def readMap(value: Map[String, Any]): IAtomContainer =
    require(value.keySet == Set("atoms", "bonds"), "CHEM.molecule() expects atoms and bonds")
    val result = builder.newAtomContainer()
    value("atoms") match
      case atoms: Vector[?] if atoms.nonEmpty && atoms.size <= maxAtoms =>
        atoms.foreach {
          case symbol: String if symbol.matches("[A-Z][a-z]?") =>
            val atom = builder.newInstance(classOf[IAtom], symbol)
            require(Option(atom.getAtomicNumber).exists(_.intValue() > 0), s"unknown element: $symbol")
            result.addAtom(atom)
          case _ => throw IllegalArgumentException("atoms must contain element symbols")
        }
      case _ => throw IllegalArgumentException(s"atoms must be a list of 1 to $maxAtoms elements")

    def atomIndex(value: Any): Int = value match
      case index: Long if index >= 0 && index < result.getAtomCount => index.toInt
      case _ => throw IllegalArgumentException("bond endpoints must be valid zero-based atom indices")

    value("bonds") match
      case bonds: Vector[?] if bonds.size <= maxAtoms * 4 =>
        bonds.foreach {
          case bond: Map[?, ?] if bond.keySet == Set("from", "to", "order") =>
            val fields = bond.asInstanceOf[Map[String, Any]]
            val from = atomIndex(fields("from"))
            val to = atomIndex(fields("to"))
            require(from != to && result.getBond(result.getAtom(from), result.getAtom(to)) == null,
              "self-bonds and duplicate bonds are invalid")
            val order = fields("order") match
              case 1L => IBond.Order.SINGLE
              case 2L => IBond.Order.DOUBLE
              case 3L => IBond.Order.TRIPLE
              case _ => throw IllegalArgumentException("bond order must be 1, 2 or 3")
            result.addBond(from, to, order)
          case _ => throw IllegalArgumentException("each bond requires from, to and order")
        }
      case _ => throw IllegalArgumentException("bonds must be a bounded list")
    addHydrogens(result)

  override def preview(value: TypedValue): Map[String, Any] =
    Map("summary" -> new String(value.payload, UTF_8), "format" -> "SMILES")

  def renderPng(smiles: String): Array[Byte] = read("chemical structure preview") {
    val structure = parse(smiles)
    require(structure.getAtomCount > 0 && structure.getAtomCount <= maxAtoms,
      s"chemical structures require 1 to $maxAtoms atoms")
    val depiction = new DepictionGenerator().withSize(640, 400).withMargin(62).withFillToFit().withAtomColors()
      .withBackgroundColor(Color.WHITE).depict(structure).toImg
    try
      val output = new ByteArrayOutputStream()
      require(ImageIO.write(depiction, "png", output), "PNG encoding is unavailable")
      output.toByteArray
    finally depiction.flush()
  }

  override def prepareMatch(pattern: Any, context: ValueContext): TypedValue => Boolean =
    val matcher = pattern match
      case text: String =>
        require(text.nonEmpty && text.length <= 2048 && !text.exists(_.isWhitespace),
          "SMARTS must contain a single pattern of at most 2048 characters")
        try SmartsPattern.create(text)
        catch case ex: IllegalArgumentException => throw IllegalArgumentException("invalid SMARTS pattern", ex)
      case _ => throw IllegalArgumentException("CHEM =~ expects a SMARTS string")
    value => matcher.matches(parse(new String(value.payload, UTF_8)))

private object ChemicalSubstructure extends RelationshipProvider:
  override val id = "chem_substructure"
  override val description = "当目标 SMARTS 模式匹配源分子的子结构时，推导包含关系。"
  override val fromTypes = Set(StructureType.id)
  override val toTypes = Set("STRING")

  override def bind(options: Map[String, Any]): (Any, Any, ValueContext) => Boolean =
    require(options.isEmpty, "chem_substructure has no options")
    (left, right, context) => StructureType.prepareMatch(right, context)(left.asInstanceOf[TypedValue])
