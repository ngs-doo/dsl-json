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

Unknown-type policy (optional) — typed, and `UnknownTypes` comes with the plugin's
`autoImport` (no import needed): `Warning` (default) warns and falls back to runtime
reflection, `Allow` generates the converter without the unsupported fields (Java's
`UnknownTypes.ALLOW`), `Error` fails generation:
```scala
dslJsonUnknownTypes := UnknownTypes.Allow
```

Annotation scanning (optional) — which external annotation families the generator reads.
All three default to `false`, matching the runtime: dsl-json-scala's analyzers read no external
annotations (creator discovery there needs `Settings.creatorMarker`, empty by default), so by
default the generator ignores those annotations too and a class annotated only with such a
creator is not discovered — runtime reflection takes over. Switch a family on to have the
converter honor it: wire names, ignores, required/index, creators and `@JacksonInject`. These
are the Scala counterpart of the Java processor's `dsljson.jackson` / `dsljson.jsonb` options
(gson has no Java option):
```scala
dslJsonJackson := true  // @JsonProperty, @JsonIgnore, @JsonCreator, @JacksonInject
dslJsonJsonb := true    // @JsonbProperty, @JsonbTransient, @JsonbCreator
dslJsonGson := true     // @SerializedName
```

Annotation usage (optional) — how types referenced by an annotated model are handled
(Java's `dsljson.annotation`). `Implicit` is the default, like the Java processor's: a
referenced type without an annotation of its own gets a converter too, so pre-existing classes
are covered at compile time. The strict modes fail generation instead:
```scala
dslJsonAnnotationUsage := AnnotationUsage.Explicit         // a referenced type must be annotated
dslJsonAnnotationUsage := AnnotationUsage.NonJavaOrScala   // Implicit, but a java.*/scala.* type
                                                           // without a converter fails
```
`Implicit` costs generated sources, and two `Configuration`s registering the same type race in
`ServiceLoader` order (last write wins) — a hand-written `Configuration` and a generated one for
the same class have no defined order.

Opting classes out (optional) — listed FQCNs are filtered out before extraction, so even the
shapes that fail generation with a hard error (an unreachable `@JsonCreator` member, invalid
converter usage) stay out of the build and the runtime analyzers keep serving them. Names may
use `.` or `$` for nesting, and an ignored class is also excluded from implicit discovery:
```scala
dslJsonIgnoreClasses := Seq("com.example.LegacyModel", "com.example.Other$Inner")
```

Scanning other modules' classes (optional) — `dslJsonGenerate` is per project and scans that
project's own compile classes, so a model compiled in a sibling module is invisible to it —
unless the referencing project pulls it in through implicit discovery, which emits a converter
for a referenced type into the referencing project's output. Point the generator at more class
directories when the models should be generated deliberately:
```scala
dslJsonScanDirectories += (models / Compile / classDirectory).value
```
The converters are emitted into this project's output, so the scanned types have to be on its
compile classpath — otherwise the generated sources do not compile. Generating in the module
that owns the models is usually the better wiring: scanning the same classes from two projects
emits two `Configuration`s for one type and `ServiceLoader` order decides which one wins.
`dslJsonIgnoreClasses` is the escape hatch when a type must be generated exactly once. A scanned
directory is part of the fingerprint, so recompiling it regenerates its consumers.

Service registration (optional) — generated converters are found through dsl-json's naming
convention (`<package>._<Class>_DslJsonConverter`), applied on first lookup; that needs no build
wiring beyond the source directory above. `dslJsonServices := true` additionally writes
`META-INF/services/com.dslplatform.json.Configuration` listing them, which registers them eagerly
at `includeServiceLoader()` time (the Scala counterpart of the Java processor's
`dsljson.configuration`). A service file is a resource, so the build puts its directory on the
resource path:
```scala
dslJsonServices := true
Compile / unmanagedResourceDirectories += dslJsonServiceDirectory.value
```

Generate and compile:
```
sbt dslJsonGenerate compile
```

Generation reflects over compiled classes, so it runs in two phases: models are compiled
first, generated converter sources are written to `target/dsl-json-generated` (the
`dslJsonGeneratedDirectory` setting — added to the source directories by the build line
above) and compiled by the following `compile`. Run `dslJsonGenerate` again after changing
annotated classes.

The task is incremental. Every run records a fingerprint of what generation depends on — the
model sources, the generation settings and the classpath — in
`target/dsl-json-generated/.dsl-json-inputs`, next to the converters it produced:

* **nothing changed** — the generator is not started at all and the output is left untouched,
  so the `compile` that follows has nothing to rebuild
* **something changed** — the output directory is cleared and the sources regenerated. A
  converter left over from a model that was removed or is no longer supported would otherwise
  fail the phase-1 compile and block regeneration itself, which is why the clear happens
  first. The previous sources are copied aside before that, and any converter whose new output
  is byte-identical goes back with its old timestamp — so the `compile` that follows rebuilds
  only the converters that actually changed, not all of them
* **a dependency swap alone** (a new dsl-json-scala, a changed sibling module) needs no clear —
  the existing converters still compile — but it does regenerate, because the generator
  resolves delegates through that classpath

A fingerprint covers the model sources and the settings; it does not see a class file edited
by hand. `sbt clean` regenerates everything.

Catching a build that never generated (`dslJsonCheck`) — a plain `compile` cannot depend on
generation, because the generator reflects over compiled classes and the dependency would
cycle. Nor can a plugin warn from a pre-compile hook: sbt drops plugin-provided additions to
`sourceGenerators` and `unmanagedSourceDirectories` (verified; `scalacOptions` additions
survive, these do not), and `Compile / compile` itself is too internal to override. So an
annotated project whose converters were never generated compiles fine and silently runs on
runtime reflection. `dslJsonCheck` is what makes that visible — run it from CI, or beside
`dslJsonGenerate`:
```
sbt dslJsonCheck
```
It reports `never generated`, `stale`, `incomplete` or `up to date`, comparing the recorded
fingerprint with the current sources and settings.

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

Tuples are served: `scala.TupleN` is a case class, so a tuple field is a nested delegate whose
type expression resolves to dsl-json-scala's `ScalaTupleAnalyzer` — the same ARRAY (positional)
converter runtime analysis builds, byte for byte. An existential element (`(Any, Int)`,
`Tuple2[_, Int]`) becomes an Object element delegate, like `List[_]`.

`Char`, enums, `Either`, types without a registered converter, ... make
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

`hashMatch` — dispatch is always by the FNV-1a-32 hash of the wire name (`reader.fillName()`,
one `case` label per hash), the way the Java processor does; the hash decides on its own while
it is unambiguous (a single name behind it, a single property to bind). Exact-name verification
(`reader.wasLastName`) is injected when the hash is ambiguous — alternative names, or two
properties whose names collide — and always when `hashMatch = false` is set on the property
(Java's `fullMatch`, its negation), so a different name that happens to hash the same is treated
as an unknown property instead of binding to it. A mismatch follows the class `onUnknown`
behavior: skipped, or a parse error under `FAIL`.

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
  `com.dslplatform.json.processor.NamingStrategy`. It receives one
  `com.dslplatform.json.processor.PropertyInfo` per property (carrying `ownerName()`,
  `id()`, `name()`, `alias()`, `alternativeNames()`, `index()`, `mandatory()` and
  `typeName()`) and returns the JSON name per property, keyed by those same `PropertyInfo`
  instances; a property absent from the map keeps its own name. The built-ins
  `MinifiedNaming`, `PascalCaseNaming`, `SnakeCaseNaming` and `CamelCaseNaming` are available
  too. The older id-keyed `prepareNames(Map<String, AttributeInfo>)` overload still works but
  is deprecated
- `minified = true` — deprecated shorthand for the built-in `MinifiedNaming` strategy
  (equivalent to `namingStrategy = classOf[MinifiedNaming]`). The naming strategy is the
  permanent abstraction; the flag is expected to be removed

Build wide naming (optional) — the FQCN of a `NamingStrategy` applied to every
`@CompiledJson` class; a class level `namingStrategy` overrides it. This is the Scala
counterpart of the Java processor's `dsljson.naming`:

```scala
dslJsonNaming := Some("com.dslplatform.json.processor.PascalCaseNaming")
```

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
