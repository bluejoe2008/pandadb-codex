package pandadb

import pandadb.spi.{RelationshipProvider, ValueContext, ValueKind}

private[pandadb] final case class BoundRelation(
    rule: RelationRule, provider: RelationshipProvider, test: (Any, Any, ValueContext) => Boolean
):
  def from: Endpoint = rule.from
  def to: Endpoint = rule.to
  def name: String = rule.name

private[pandadb] final class DerivedRelations(rules: Vector[RelationRule], plugins: Plugins = Plugins.empty, extracted: Vector[ExtractedProperty] = Vector.empty):
  val properties = new DerivedProperties(extracted, plugins)
  val all: Vector[BoundRelation] = rules.map { rule =>
    val provider = plugins.relationshipProviders.getOrElse(rule.provider,
      throw IllegalArgumentException(s"relationship ${rule.name} requires plugin rule ${rule.provider}"))
    BoundRelation(rule, provider, provider.bind(rule.options))
  }
  private val byName = all.groupBy(_.name)

  all.groupBy(binding => (binding.name, binding.from, binding.to)).valuesIterator.foreach { bindings =>
    bindings.indices.foreach { i =>
      bindings.drop(i + 1).foreach { other =>
        val provider = bindings(i).provider
        require(provider.fromTypes.intersect(other.provider.fromTypes).isEmpty ||
          provider.toTypes.intersect(other.provider.toTypes).isEmpty,
          s"ambiguous relationship binding: ${other.name} at ${other.from.label} -> ${other.to.label}")
      }
    }
  }

  def named(name: String): Vector[BoundRelation] = byName.getOrElse(name, Vector.empty)

  def matches(context: ValueContext, binding: BoundRelation, from: Node, to: Node, read: (Node, String) => Any): Boolean =
    def operands(candidate: BoundRelation): Option[(Any, Any)] =
      if !from.labels.contains(candidate.from.label) || !to.labels.contains(candidate.to.label) then None
      else for
        left <- Option(read(from, candidate.from.property))
        if candidate.provider.fromTypes(ValueKind.of(left))
        right <- Option(read(to, candidate.to.property))
        if candidate.provider.toTypes(ValueKind.of(right))
      yield (left, right)

    operands(binding).exists { (left, right) =>
      require(!named(binding.name).exists(other => other != binding && operands(other).nonEmpty),
        s"ambiguous ${binding.name} rules for nodes ${from.id} and ${to.id}")
      binding.test(left, right, context)
    }
