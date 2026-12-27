# dsl-json Scala

Scala support for [dsl-json](../README.md): runtime binding for Scala types, plus a
compile-time converter generator for `@CompiledJson`-annotated classes.

## Runtime support

* Scala collections, `Iterator`, `Option`, tuples, primitives and boxed primitives, `BigDecimal`,
  `BigInt`, `UUID` and more work without extra annotations — they are analyzed at runtime
* `sealed trait` enums (the Scala enum pattern) are served by the runtime
  `ScalaEnumAsTraitAnalyzer` baseline
* Java enums are **not** resolved by bare Scala settings — compose the Java baseline:
  `new DslJson.Settings[Any]().resolveReader(EnumAnalyzer.CONVERTER).resolveWriter(EnumAnalyzer.CONVERTER)`
* Scala-specific API via `DslJsonScala` (`decode[T]` / `encode` with TypeTags)

## Compile-time codegen

The generator (`com.dslplatform.json.codegen.Main`) scans **compiled** classes for
`@CompiledJson`, extracts case-class/plain-class shapes through Scala reflection and emits
plain Scala converter sources — the generator itself is not needed at runtime.

Build setup — the sbt plugin, its settings and the incremental behaviour — is in
[sbt-dsl-json/README.md](../sbt-dsl-json/README.md).

Two ways to run it:

* **sbt-dsl-json plugin** — the `dslJsonGenerate` task compiles the models first, forks
  `Main`, and puts the output into `target/dsl-json-generated` (added to the sources
  automatically); then `compile`
* **directly** — `sbt "runMain com.dslplatform.json.codegen.Main <outDir> <classesDir> [<classesDir>...] [--unknown=ALLOW|ERROR|WARNING] [--jackson=true|false] [--jsonb=true|false] [--gson=true|false] [--annotation=IMPLICIT|EXPLICIT|NON_JAVA_OR_SCALA] [--naming=<NamingStrategy class>] [--services=<dir>] [--ignore=<ClassA,ClassB>]"`
  (or fork `java -cp <deps> com.dslplatform.json.codegen.Main ...` as the plugin does). The
  three scan flags pick the external annotation families that are read at all — an off family
  is invisible to discovery, to property options and to creator lookup. `--ignore=` opts the
  listed classes out of generation entirely (sbt: `dslJsonIgnoreClasses`, see
  [sbt-dsl-json/README.md](../sbt-dsl-json/README.md))

Generated converters register themselves through dsl-json's external-converter convention
(`_<Class>_DslJsonConverter` next to the model): the first lookup of a covered class loads
and applies it by name. This requires the `DslJson` settings to know the classloader holding
them — `includeServiceLoader(loader)` adds it to the convention scan.

`--services=<dir>` additionally writes `<dir>/META-INF/services/com.dslplatform.json.Configuration`
listing every generated Configuration (sbt: `dslJsonServices` + `dslJsonServiceDirectory`), which
registers them eagerly at `includeServiceLoader()` time instead of on first lookup — the Scala
counterpart of the Java processor's `dsljson.configuration`. It is off by default: the convention
needs no build wiring, while a service file is a resource, so the build has to put its directory
on the resource path (`Compile / unmanagedResourceDirectories`).

### What is generated

* case classes (OBJECT format), plain classes, ARRAY (positional) and dual formats
* `@JsonAttribute` — `name`, `index`, `ignore`, `mandatory`, `nullable`, `converter`,
  `hashMatch`. A converter's `JSON_DEFAULT` (static constant field or static accessor — Java's
  `ConverterInfo.defaultValue`) replaces the type default in the generated code:
  missing-property var inits — null handling is untouched by it. A standalone
  `@JsonConverter(target = X)` class associates automatically: properties of type X
  convert through the converter — the association beats the default delegate/probe
  behaviour, an explicit `@JsonAttribute(converter = ...)` wins over it, and
  `@CompiledJson` types keep their own behaviour. Referenced converters are validated
  in all three Java declaration forms — the modern `JSON_READER`/`JSON_WRITER` members
  (static field or method), the `getJSON_READER`/`getJSON_WRITER` accessors and the
  legacy `read`/`write` methods — and the emitted code references the members the
  converter declares; a declared `JSON_BINDER`/`getJSON_BINDER`/`bind` member is
  validated too (Java errors on an invalid binder type — the port rejects the
  converter, warn + runtime fallback) and the generated **bind** path delegates to it
  with the current field value (Java's `ConverterTemplate`: `converter.bind(reader,
  instance.field)`) — the field instance is reused, the converter owns null handling
  and the value may be null, exactly like Java. The read path always reads
* `Iterator[T]` — decoded lazily (revenj's `Streaming<T>` maps to it): the array's raw bytes are
  captured once so the enclosing object can finish parsing, and elements are deserialized on
  `next()` from a child reader over the capture. Encoding writes it like any other collection;
  the generator delegates to the same runtime converter as the other collections
* wire names with special characters — quotes, backslashes and control chars in an
  `@JsonAttribute(name = …)`/`alternativeNames` entry are escaped twice: into the generated
  Scala literal and into the JSON the writer emits, so they round-trip. The Java processor
  escapes the literal (`switchNameLiteral`/`charArrayBody`) but writes the name raw, which is
  not valid JSON for such names
* tuples — `scala.TupleN` is a case class, so a tuple field classifies as a nested delegate
  whose type expression resolves to `ScalaTupleAnalyzer`: the same ARRAY (positional) converter
  runtime analysis builds, so generated and runtime-annotated models interoperate byte for byte.
  An existential element (`(Any, Int)`, `Tuple2[_, Int]`) becomes an Object element delegate,
  like `List[_]`/`Map[_, _]`
* annotation usage (`--annotation=`, sbt `dslJsonAnnotationUsage`) — how types referenced by an
  annotated model are handled, the Scala counterpart of Java's `dsljson.annotation`:
  **IMPLICIT** (default, like the Java processor's) also emits converters for referenced types
  that carry no annotation of their own, so pre-existing classes are covered at compile time —
  their shapes are extracted either way (that is how the delegate is typed), but without this
  mode nothing is emitted for them and the runtime analyzers (`ConfigureScala`, shipped through
  the service file) serve them, which also matters under bare settings where no analyzer is
  registered; **EXPLICIT** fails generation when a reference has no annotation (annotate it,
  `@JsonAttribute(ignore = true)` the property, or register a converter); **NON_JAVA_OR_SCALA**
  is IMPLICIT plus a failure for a `java.*`/`scala.*` type the generator cannot serve — JDK and
  Scala-library types must bring their own converter (Java's `NON_JAVA` covers `java.*` only).
  In IMPLICIT mode a referenced type that cannot be extracted warns and stays with the runtime
* property dispatch — always by the FNV-1a-32 hash of the wire name (`reader.fillName()`, one
  `case` label per hash); the hash decides on its own while it is unambiguous, and exact-name
  verification is injected for ambiguous hashes (alternative names, colliding property names)
  and always for a `hashMatch = false` property (Java's `fullMatch`) — its mismatching name
  then follows the class `onUnknown`
* Jackson/JSON-B/gson property annotations — recognized the way the Java annotation
  processor recognizes them: `@JsonProperty` (value → wire name, `index`, `required` →
  mandatory), `@JsonIgnore`/`@JsonbTransient`, `SerializedName`/`@JsonbProperty`; `@JsonAttribute`
  wins per field. Ignore annotations are applied before the structural checks — an
  ignore-annotated getter needs neither a setter nor a fluent builder method, so
  trait-internal pseudo-properties (revenj's `deepCopy`/`getDependencies`/…) can be
  marked away. The non-null markers are not recognized (the Java processor gates those
  behind its own option). **Every family is off by default** — `--jackson=` / `--jsonb=` / `--gson=`
  on the generator (`ScanOptions.None` / `ScanOptions.All`, sbt: `dslJsonJackson` /
  `dslJsonJsonb` / `dslJsonGson`) opt in. That matches the runtime, which reads no external
  annotations at all (its creator discovery fires only for `Settings.creatorMarker` markers,
  empty by default); with a family off it contributes no wire names, ignores, required flags or
  creators, and a class annotated only with its creator is not discovered. The Java processor is
  more permissive — its property-level recognition is unconditional and only creator discovery is
  gated (`dsljson.jackson` / `dsljson.jsonb`)
* builders — a no-arg companion method returning a companion-nested builder type plus a
  no-arg `build` method returning the model (the Java processor's `BuilderInfo` parity);
  Java's Case A is covered too — an annotated (`@CompiledJson`/`@JsonCreator`/`@JsonbCreator`)
  zero-arg `build` method inside the companion-nested builder type is discovered even
  without a factory method (the emitted construction is then `new Builder()…build()`, so
  the builder needs a no-arg primary constructor):
  the reader constructs through `factory().property(v)….build()` — properties match
  fluent builder methods BY NAME (one parameter, returning the builder type; a wrong
  return type warns and the property is rejected), setters and the model constructor take
  no part, so a private model constructor is fine. Plain classes only. An explicit
  `@JsonCreator`/`@JsonbCreator` (companion factory or constructor) wins over the builder
  — Java's `usesBuilder()` rule: "builder can be invalid, so execute it only when other
  methods are not available". When construction goes through a creator, the primary-ctor
  rules (accessibility, bare/injected params) don't apply; the creator constructor itself
  must be reachable from the generated code (a bare private one skips with a warning —
  reflective construction is not implemented yet)
* creators — `@JsonCreator`/`@JsonbCreator` on a companion method routes construction
  through the factory (named arguments matched by parameter name or wire name; unmatched
  factory parameters keep their defaults). On an **auxiliary constructor** it becomes the
  construction path for plain classes — parameters match properties BY NAME (wire names do
  not affect the matching, as in Java); an unmatched parameter is a hard error for
  `@CompiledJson` classes and warn-and-skip otherwise. On the primary constructor or a case
  class the default construction already applies — it works out of the box
* `@CompiledJson` options — `formats`, naming strategy, `onUnknown`, `objectFormatPolicy`
* naming strategy (`--naming=`, sbt `dslJsonNaming`) — build wide property naming; the FQCN of
  a `com.dslplatform.json.processor.NamingStrategy` with a no-arg constructor, applied to every
  `@CompiledJson` class. A class level `namingStrategy` overrides it. The strategy receives one
  `PropertyInfo` per property (`ownerName()`, `id()`, `name()`, `alias()`, `alternativeNames()`,
  `index()`, `mandatory()`, `typeName()`) and returns the JSON name per property keyed by those
  same instances — a property absent from the map keeps its own name. `MinifiedNaming`,
  `PascalCaseNaming`, `SnakeCaseNaming` and `CamelCaseNaming` are built in; the deprecated
  id-keyed `prepareNames(Map<String, AttributeInfo>)` overload is still bridged
* mixins/polymorphism — `$type` wiring, `deserializeAs`, discriminators,
  `TypeSignature.EXCLUDE` write-only participants, case object participants
  (`MODULE$` identity — wire form is `{}` plus the `$type` entry, the `$type` name is
  the binary name with the trailing `$` dropped or the `name` alias; OBJECT format only)
  and generic participants — `$type` dispatch is manifest-free (erasure), so a generic
  implementation serves erased values through Object-filled delegates, gated on an
  `Object` converter existing (bare settings leave the trait unregistered)
* constructor defaults — a parameter with a default is optional and a missing property
  deserializes to the default; a parameter without one is inferred mandatory. Defaults are
  evaluated **per deserialization**, so non-deterministic ones (`UUID.randomUUID()`,
  counters) stay fresh — matching the runtime analyzer
* instance-reuse binding — plain classes with a no-arg constructor and setter-bound
  properties (OBJECT format only) get readers that double as `JsonReader.BindObject`
  binders, registered with `json.registerBinder`: `reader.next(Type, instance)` and the
  instance-taking deserialize APIs bind into the given instance instead of allocating
  (Java's `FormatConverter` + `BindObject` pattern — `read` binds into a fresh instance).
  Converter-typed fields delegate to the converter's own binder when it declares one
  (`C.JSON_BINDER.bind(reader, field)` / `C.getJSON_BINDER…` / legacy `C.bind(…)`), so
  nested instances are reused too. Case classes, modules, generics, ctor-bound/factory/
  creator/builder construction and dual-format shapes cannot rebind an existing
  instance and stay reader-only, mirroring the runtime analyzers (which register
  binders for the same plain-class shape)
* plain classes — getter/setter properties on a no-arg constructor; **constructor
  parameters** (`val`/`var`) are ctor-bound properties: mandatory, read into the
  constructor (declaration order), written through the getter, while the remaining body
  properties are assigned through their setters. A bare ctor parameter (no getter) can
  never receive a value and skips the class; generic plain classes with ctor parameters
  stay rejected
* `nullable = false` — JSON null coerces to the type default in both directions
* recursive shapes — a case class that references itself, directly or through other models
  (revenj aggregates do), is generated: the back-reference into the shape being extracted is
  **not** extracted as a nested shape, it becomes a delegate the converter resolves lazily on
  first use (`private lazy val delegateReaderN`), because resolving it during the converter's
  own configure would hit dsl-json's external-converter re-entrancy guard and come back null.
  Containers around a recursive element (`Option[Node]`, `List[Node]`, …) are lazy too, and a
  mutual pair needs only the back-reference lazy — the other side resolves eagerly through the
  convention probe. Java's counterpart is `Context.useLazyResolution` over `StructInfo.hasCycles`;
  generics recurse per manifest through `actualTypes`
* generics — generic case classes **and plain classes** are emitted as
  `ConverterFactory`-based converters (OBJECT, ARRAY and dual formats: a dual lookup gets
  a per-manifest `FormatDescription` dispatching on `{` / `[` like the non-generic dual
  path — writes go to the primary format; an ARRAY-only lookup gets the array converter
  directly, no dispatch): a parameterized lookup
  specializes the field delegates from the actual type arguments (including `Array[T]`
  fields in case classes — per-manifest array delegates via `Generics.makeArrayType`;
  primitive elements like `Int` produce `int[]`, which cannot pass the typed
  Any-instantiated constructor, so those manifests construct reflectively through the
  erased constructor; generic plain classes reject `Array[T]` fields and stay with the
  runtime); a raw-class lookup fills them with `Object`, gated on an `Object` converter
  existing. A `@JsonAttribute(converter = ...)` on a type-parameter field applies to the
  erased value of any manifest (runtime-value semantics): the field widens to its
  Any-substituted form, the write side casts back through an inferred-cast helper, and
  nullable stays strict — the converter owns null handling and its value type must
  conform to the declared field type. Plain classes are
  instantiated with explicit `Any` type arguments and their setters receive the
  Any-substituted values. For parameterized lookups of covered types the generated
  converter takes precedence over runtime analysis; everything else stays with the runtime

* existential containers — `List[_]`, `Map[_, _]` and `Array[_]` classify their type
  arguments as `Object` delegates, and the write side casts through the widened type
  (`List[_]` does not conform to `List[Object]`). The converter registers when the
  element delegate resolves at runtime (`Settings.withRuntime()`), and stays gated under
  bare settings. An unbounded wildcard is indistinguishable from an explicit `Any`
  argument — `List[Any]` gets the same treatment

### What is skipped (warning + runtime reflection fallback)

Anything the generator does not support is skipped with a warning and falls back to runtime
analysis — the wire format is unaffected.

**Hard errors vs warnings** (Java-processor parity): an explicitly annotated `@CompiledJson`
class whose required members are unreachable from generated code — an inaccessible primary
constructor or setter — **fails the whole generation run** (`[dsl-json] ERROR:` lines, then a
non-zero exit — the sbt plugin fails the build). Classes discovered only through
creator/Jackson annotations get the warn-and-skip treatment below. Members are reachable
when public **or** when their qualified-private qualifier is an ancestor package of the
model: generated code is emitted in the model's package, and Scala allows `private[pkg]`
access from the package and its subpackages (probe-verified) — such members are accepted.

* unknown-type fields — the Java processor's UnknownTypes setting, via `--unknown=` on the
  generator (sbt: `dslJsonUnknownTypes := UnknownTypes.Warning|Allow|Error`): **WARNING**
  (default — warn and skip the class; runtime reflection takes over), **ALLOW** (generate the
  converter without the unknown fields, as Java's ALLOW does — a ctor-bound property can't be
  omitted, so it still skips), **ERROR** (fail generation — Java's default). Java's WARNING
  generates a partial converter; Scala's WARNING keeps the runtime fallback
* bounded wildcard generic references (`List[_ <: Number]` surfaces as `List[Number]` —
  indistinguishable from the explicit bound; the Java processor maps bounded wildcards
  to their bound and reports a graceful error instead)
* `@CompiledJson` on Java **enums** — the Java annotation processor does emit enum
  converters; this generator never does (Java enums belong to the runtime baseline)
* `EnumTemplate` emission (`@JsonValue` key enums, `onUnknown = IGNORE`)
* inner classes — classes nested inside a class or trait: generated code cannot
  reference them by their dotted names (`classOf[pkg.Outer.Inner]` needs a type
  projection and construction an outer instance), so they are skipped with a warning;
  nesting inside an **object** has a stable path and is fully supported, mixin
  participants included
* a `$type` name alias or discriminator carrying quotes/escape chars — not an emission
  problem: the runtime writes both raw (`FormatDescription.quotedTypeName`,
  `MixinDescription.objectStart` builds the `{"<disc>":` prefix, and `MixinDescription`
  rejects an empty or quote-bearing discriminator outright), so such an alias is dropped
  (warn) and the binary name serves `$type` dispatch, a bad discriminator falls back to
  `$type`; Java errors on the alias instead. Property names carry no such limit
* instance-reuse binding for the shapes above — case classes, generics and dual-format
  converters register no binder, so `reader.next(Type, instance)` keeps failing fast
  for them (the runtime analyzers do not bind those shapes either)
