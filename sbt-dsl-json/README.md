# sbt-dsl-json

sbt plugin which generates [dsl-json](https://dsl-platform.com) converters for
`@com.dslplatform.json.CompiledJson` annotated Scala classes at build time, replacing
runtime reflection for those classes.

## Usage

`project/plugins.sbt`:
```scala
addSbtPlugin("com.dslplatform" % "sbt-dsl-json" % "<version>")
```

`build.sbt`:
```scala
lazy val root = (project in file("."))
  .enablePlugins(com.dslplatform.json.sbt.DslJsonPlugin)
  .settings(
    Compile / unmanagedSourceDirectories += dslJsonGeneratedDirectory.value
  )
```

Annotate classes:
```scala
import com.dslplatform.json.CompiledJson

@CompiledJson
case class Person(name: String, age: Int)
```

Unknown-type policy (optional) — `ALLOW` generates the converter without the
unsupported fields (Java's `UnknownTypes.ALLOW`), `ERROR` fails generation, empty or
`WARNING` (default) warns and falls back to runtime reflection:
```scala
dslJsonUnknownTypes := "ALLOW"
```

Generate and compile:
```
sbt dslJsonGenerate compile
```

Generation reflects over compiled classes, so it runs in two phases: models are compiled
first, generated converter sources are written to `target/dsl-json-generated` (the
`dslJsonGeneratedDirectory` setting — added to the source directories by the build line
above) and compiled by the following `compile`. Run `dslJsonGenerate` again after changing
annotated classes. The task clears `dslJsonGeneratedDirectory` before generating —
sources from an earlier run (a model removed or no longer supported since) would
otherwise fail the phase-1 compile and block regeneration itself.

A real-build end-to-end check lives in `e2e-sample/` — run it with `SBT=/path/to/sbt
./run-e2e.sh` (publishes the library and the plugin locally, then generates, compiles and
round-trips a model in the sample project, asserting the generated converters are the
ones in use at runtime).

Generated converters (`_<ClassName>_DslJsonConverter`) are discovered at runtime by
dsl-json's naming-convention lookup — no service registration is required. Classes whose
shape is not supported by the generator are skipped with a warning and remain handled by
dsl-json-scala's runtime reflection analyzers.

## Supported property types

The generator does not enumerate supported types — property types fall into three buckets:

- **Inline performance table** — the only place types are named in the codegen (a
  single private lookup map, mirroring the Java processor's `InlinedConverters`):
  `Int`, `Long`, `Double`, `Float`, `Short`, `Byte`, `Boolean`, `String`,
  `BigDecimal`, `BigInt`, `java.util.UUID`. Emitted as direct converter calls, with
  null guards for `BigDecimal`/`BigInt` (the runtime-registered readers do not handle
  JSON nulls, the generated ones do).
- **Structural** — nested `@CompiledJson` case classes, `Option[X]`, Scala collections
  (`List`, `Vector`, `Set`, `Seq`, `ArrayBuffer`), immutable `Map` and JVM arrays
  (`Array[Int]`, …, `Array[Boolean]`, `Array[Byte]` — base64, like the Java
  processor's `byte[]`); in generic classes `Array[T]` fields resolve per manifest
  through `Generics.makeArrayType`.
- **Open delegate fallback** — any other concrete type is resolved through the
  `DslJson` instance at configure time (`tryFindReader`/`tryFindWriter`), like the
  Java processor does. `java.time.LocalDate`, types with user-registered converters
  and anything added later work without generator changes. During generation,
  delegate types are validated against a live `DslJson` (mirroring the Java
  processor's `TypeSupport` probe); classes with unresolvable delegate types are
  skipped with a warning.

Per-property converters via `@JsonAttribute(converter = ...)` (see above).

`Char`, tuples, enums, `Either`, types without a registered converter, ... make
the generator skip the class with a warning; runtime reflection handles it as
before. `Array[String]` and other reference-type arrays are served —
dsl-json-scala's `ConfigureScala` registers the library's `ArrayAnalyzer` for
them; primitive arrays keep the core `NumberConverter` path.

## Supported @JsonAttribute options

Property level:

- `name` / `alternativeNames` — custom JSON property name(s)
- `ignore = true` — property is neither read nor written (ignored constructor parameters
  still receive a default value)
- `mandatory = true` — parsing fails when the property is missing from the JSON object,
  with the same aggregated error message the runtime analyzers produce, and the property
  is always **written** — emitted even when `omitDefaults`/`omitNulls` (or codegen
  `objectFormatPolicy = MINIMAL`/`NON_NULL`) would otherwise skip it, because a required
  field must always appear on the wire
  - Note the distinction with *inferred* mandatory: a constructor parameter without a
    default is inferred mandatory on read (missing property is a parse error) but stays
    read-only — it is still omitted under a minimal/omit policy. Only an explicit
    `@JsonAttribute(mandatory = true)` forces the write side
  - Divergence from runtime reflection: reflection does not read `@JsonAttribute` at all,
    so under reflection a defaulted field is always optional and an explicit `mandatory`
    is ignored
- `index = n` — properties with an explicit index are serialized first, ordered by index;
  the rest keep their declaration order
- `includeToMinimal = IncludePolicy.ALWAYS` — property is always serialized, even when
  `skipDefaultValues` is enabled and the value is default/null
- `converter = classOf[X]` — per-property converter; `X` must expose `JSON_READER`
  (`JsonReader.ReadObject`) and `JSON_WRITER` (`JsonWriter.WriteObject`) members, e.g.
  a Scala `object X { val JSON_READER = ...; val JSON_WRITER = ... }` or a Java class
  with public static fields. Only reference types are supported — a converter on a
  primitive property makes the generator skip the class.
  On a type-parameter field (`Box[T]` + a converter on `value: T`) the converter applies
  to the erased value of any manifest — runtime-value semantics: the field widens to its
  Any-substituted form, the write side casts back through an inferred-cast helper, and
  nullable stays strict (the converter owns null handling; its value type must conform to
  the declared field type).

- `nullable` — Scala treats a bare (non-Option) field as non-null, so null handling is
  opt-in per field. Unset is strict: a JSON `null` for a bare field is a parsing error,
  and a null field value fails serialization when it would reach the wire (minimal
  serialization skips nulls silently). `Option[X]` fields are exempt — `None` is their
  null representation.
  - `nullable = true` — explicit pass-through: JSON null deserializes to null and a null
    field serializes as `null`.
  - `nullable = false` — coercion to the type's default in both directions: JSON null
    and missing properties deserialize to the default, and a null field serializes as
    the default. Defaults follow the Java processor's: `String` → `""`,
    `BigDecimal`/`BigInt` → `0`, `java.util.UUID` → `MIN_UUID`, collections and maps →
    empty (`Nil`, `Map.empty`, ...), JVM arrays → empty. Types without a natural default
    (nested classes) behave as unset (strict); primitives are exempt (they cannot be
    null).

Runtime reflection (no codegen) coerces like `nullable = false` on the write side: a
null field value serializes as the type default. On the read side mandatory wins over
coercion — a missing property follows the declared constructor default or fails with
"Mandatory property (x) not found"; only an explicit JSON `null` coerces to the type
default. Types without a natural default (nested classes) keep rejecting null, and
`Option` is exempt. Detecting `nullable = true` annotations at runtime is deferred.

`hashMatch` has no effect — generated readers always match property names exactly.

The same options are honored on plain (non-case) classes with public no-arg constructors
and complete getter/setter pairs, where annotations are read from the backing fields.
Plain classes have no constructor defaults and no mandatory rule, so a missing property
leaves the field as constructed while a JSON `null` coerces to the default.

## Supported @CompiledJson options

Class level:

- `onUnknown = Behavior.FAIL` — unknown properties fail parsing with the same error the
  Java processor produces; the default skips them
- `objectFormatPolicy` — class-level override of the runtime `omitDefaults`/`omitNulls`
  settings: `FULL` always serializes everything, `MINIMAL` always applies minimal
  serialization, `NON_NULL` keeps primitive defaults but omits null references, and
  `EXPLICIT` includes only properties marked with `@JsonAttribute` (every constructor
  parameter of a case class must be annotated)
- `formats` — `OBJECT` (default), `ARRAY` (positional `[v1,v2,...]` serialization in
  `index` order) or both; with both formats the first declared one is used for
  serialization while deserialization accepts either. Array format on a plain class
  with multiple properties requires every property to be indexed, and index values
  must be distinct
- `namingStrategy = classOf[X]` — custom property naming; `X` must be a class with a
  no-arg constructor implementing
  `com.dslplatform.json.processor.NamingStrategy`, receiving one `AttributeInfo` per
  property and returning the id→JSON-name map. The built-in
  `com.dslplatform.json.processor.MinifiedNaming` is available too
- `minified = true` — deprecated shorthand for the built-in `MinifiedNaming` strategy
  (equivalent to `namingStrategy = classOf[MinifiedNaming]`). The naming strategy is the
  permanent abstraction; the flag is expected to be removed

Polymorphism via mixins is supported: `$type` wiring for annotated implementations,
`deserializeAs` (write-only wiring with the target's reader aliased onto the trait),
`discriminator` and `name` aliases, class-level discriminator hints and
`typeSignature = TypeSignature.EXCLUDE` (write-only mixin — reads fail fast) are
generated. Case objects are supported as participants too — `MODULE$` identity, wire
form is `{}` plus the `$type` entry (the `$type` name is the binary name with the
trailing `$` dropped or the `name` alias; OBJECT format only). Generic participants are
wired too, with erased values (Object-filled delegates, gated on an `Object` converter).
Skipped with a warning (runtime reflection takes over): inner classes — participants
nested inside a class or trait (nesting inside an object has a stable path and is
supported). See [scala/README.md](../scala/README.md) for the
full supported/skipped matrix.
