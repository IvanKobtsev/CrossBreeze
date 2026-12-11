# CrossBreeze

XCSS language support for WebStorm 2026.3+: diagnostics, go-to-definition, find
references, hover, lexical highlighting, semantic highlighting, and source formatting.

## Download and install

1. Open [GitHub Actions](https://github.com/IvanKobtsev/CrossBreeze/actions/workflows/ci.yml)
   and select a successful CI run. You must be signed into GitHub to download artifacts.
2. Download the artifact for your WebStorm installation's OS and CPU architecture.
   For example, choose **crossbreeze-windows-x86_64** for 64-bit Intel or AMD
   Windows, or **crossbreeze-mac-arm64** for an Apple Silicon installation.
3. Extract GitHub's artifact archive. Keep the inner platform-specific plugin ZIP intact.
4. In WebStorm, open **Settings → Plugins → gear → Install Plugin from Disk**,
   select that inner ZIP, and restart if prompted.

Each platform-specific plugin ZIP includes a standalone Rust language server.
No Node.js interpreter is required. Linux bundles use musl binaries.
CI builds native executables on platform runners and assembles six plugin ZIPs.
Artifacts expire after 30 days.

## Project behavior

CrossBreeze indexes XCSS in project content roots and follows explicit XCSS imports.
The stylesheet scan skips `.git`, `.idea`, `node_modules`, `dist`, `target`, `build`, `coverage`,
symlinked directory trees, and IDE excluded roots. Open unsaved documents override
disk contents. Files outside project roots are analyzed in isolation.

Relative imports and static `tsconfig.json` / `jsconfig.json` path aliases are
supported, including inherited JSON configuration. CrossBreeze does not execute
Vite or other JavaScript configuration. Project settings provide alias overrides:

```json
{ "@styles/*": ["src/styles/*"] }
```

Overrides take precedence, with paths relative to the containing project content
root. Configuration changes restart the server. The status-bar item shows server
state; click it or choose **Tools → Restart CrossBreeze Language Server** to restart.
Semantic colors can be customized under **Editor → Color Scheme → XCSS**. Lexical
highlighting remains available when the server is unavailable.

Hover over XCSS symbols to see formatted declarations with analyzed types.
Callable hints show parameter types, defaults, return types for functions, and
content support. Registered variables include their initial value and inheritance
behavior; constants show their initializer source without evaluating expressions.
The declaring source path appears at the bottom beside the XCSS file icon, relative
to its workspace root or absolute when outside the workspace. These hints use the same
analysis as navigation and follow unsaved edits.

Basic editing also works without the server: the IDE's line and block comment
actions use CSS `/* ... */` comments, braces/parentheses/brackets and quotes are
paired automatically, and Enter preserves indentation and adds a configured
indent level inside opening delimiters. Enter between a matching pair places
the closing delimiter on its own line. Pair insertion follows the IDE's Smart
Keys settings; indentation uses the file's code-style tab/space settings.
When only tabs or spaces precede the caret, Backspace removes that indentation
and the preceding newline in one press, preserving any text after the caret.
On the first line, it clears the indentation to the start of the file.

Use **Code → Reformat Code** for whole-file XCSS formatting. The formatter runs
in the native Rust engine through the language server and includes XCSS variables,
constants, injections, utilities, calls, and ordinary CSS. It uses the file's IDE
indentation settings, right margin, and line separator. Configure defaults under
**Editor → Code Style → XCSS**. A running language server is required.

CSS reference fixtures follow Prettier 3.6.2; exhaustive output compatibility is
not guaranteed. Syntax errors leave the document unchanged; unresolved imports
and semantic warnings do not block formatting. `@raw` bodies, unknown at-rules,
and nodes following `/* prettier-ignore */` stay verbatim. Formatting preserves
comments and declaration/import order. Selection and on-type formatting are not
provided.

The **Selectors** color group provides separate styles for classes, IDs, tags,
attribute names, pseudo-classes, pseudo-elements, universal selectors, nesting,
combinators, and namespace prefixes. Full selector classification uses the XCSS
language-service selector API. Specificity is
calculated by XCSS's selector API; editor specificity hints and warnings are not
enabled in this release.

Ctrl/Cmd-click and **Go to Declaration** follow `styles.button`
to all its selectors, an `xVars={{ buttonWidth: ... }}` key to its variable declaration,
`Variants<"Button">` to the group name, and a typed value such
as `variant="primary"` to its member in the `@variants` list. **Show Usages**
works from those references and their stylesheet declarations. Variant members
have separate usages for each group, even when they use the same class.

Import styles with `import styles, { type Variants } from "./button.xcss"`.
Ctrl/Cmd-click on `styles` opens the stylesheet and on `Variants` opens its
group declarations. WebStorm
shows a chooser when there are several destinations. Set colors for XCSS
imports, class names, and exported variable names under **Editor → Color
Scheme → XCSS → TypeScript**.

Completion uses the same module and group information. It suggests styles-map
keys, group names, contextual variant values, and class names inside
`@variants` and `composes`. TypeScript features use the file's project
configuration, and usages include matching files that are closed in the editor.

In XCSS, completion offers CSS and XCSS at-rule names after `@`. Callable
completion after `@:` uses local, imported, namespace-qualified, and uniquely
resolved global symbols: functions in values, utilities and injections in
statements. Names match case-insensitive subsequences, so `Grid` or `egc` can
find `equalGridColumns`. The IDE filters an open lookup locally as you type;
accepting a suggestion replaces only the name and preserves arguments and bodies.
The same fuzzy lookup suggests CSS variables after `--` and in the first argument
of `var(...)`, and constants and callable parameters after `$`. XCSS determines
visibility, lexical scope, and declaration order. Accepting a suggestion replaces
the reference, including any existing suffix, and preserves surrounding expressions
and `var()` fallbacks. Candidate support uses the published XCSS 0.22.0 engine
bundled with CrossBreeze.

For an unknown dot-access styles member such as `styles.button`, choose
**Create class 'button' in …** from completion or Alt+Enter to append an empty
rule to its imported XCSS module. Completion offers creation only when no other
suggestions match the typed name. The module stays closed and the source text
and caret stay unchanged. Creation follows `namingConventions.classes` in the
nearest `xcss.config.json` within the workspace, defaulting to camelCase (which
also permits PascalCase). Only names already valid for that convention qualify;
bracket access and automatic name conversion are not supported.

In TSX, direct `xVars` keys use the same fuzzy lookup, for example
`xVars={{ egc: '2px' }}`. Candidates come from the default-imported stylesheet's
variable aliases; typing filters the open lookup locally, and acceptance
preserves the value. Other TypeScript objects retain native IDE completion.

### Inline XCSS diagnostics

WebStorm underlines XCSS analyzer errors in open stylesheets and in TypeScript
files covered by a project configuration. Hover over a highlight to see its
stable `XC-*` code and explanation. TypeScript diagnostics cover unknown
classes, exported variables and variant groups, invalid variant values, unresolved
XCSS imports, and invalid `xClass` and `xVars` JSX attributes. Unsaved stylesheet
and TypeScript edits refresh the highlights.

### Guided Vite setup

CrossBreeze checks Vite packages when you open a project, including packages
that have yet to use XCSS. Choose **Review setup** to see the missing steps and
a diff for each proposed file. **Apply** writes the reviewed changes in one
undoable command. **Don't show again** dismisses the offer for that package.

Setup can register `@cross-css/vite`, add the TypeScript client declaration,
and configure the `xClass` and `xVars` JSX runtime for React TypeScript projects.
It uses the app's TypeScript config when the root config only references other
projects. If the dependency is missing, the review shows the install command.
Dynamic Vite configs and conflicting JSX settings show the manual step instead.
JavaScript-only projects receive the Vite plugin setup for stylesheet imports.

### TypeScript declaration setup outside Vite

When an XCSS file or a TypeScript file importing XCSS is opened, CrossBreeze
shows an editor banner if its TypeScript project is missing XCSS declarations.
Choose **Add declarations** to create and open `xcss-env.d.ts` with a reference
to `@cross-css/vite/client`. The file is placed in the configured source
root, otherwise `src` when present, otherwise beside the TS configuration.
The Vite plugin's client declaration must already be installed in the project.

Existing client references, ambient `*.xcss` declarations, and the tsconfig
`types` option suppress the banner, including inherited settings. If the default
filename is occupied, CrossBreeze uses `crossbreeze-xcss-env.d.ts`. If an explicit
file list or exclusion prevents TypeScript from including the new file, the
banner offers to open the TypeScript configuration.

## CSS validation

CrossBreeze checks ordinary CSS declaration names and values as you type, including
inside nested rules, keyframes, and injection definitions. For example, `dispay:
flex` reports an unknown property, `display: fex` reports an invalid value, and a
`time` variable used for `width` reports a type mismatch. These are warnings and
appear alongside native XCSS diagnostics.

**Check CSS property names** and **Check CSS values and types** can be switched
independently in the project's CrossBreeze settings. Both are enabled by default.
Changing them restarts the language server.

Validation uses CSSTree and the XCSS parser/resolver without compiling CSS. Typed
references use internal representative values (for example, `1s` for `time` and
`1` for `number`); warnings always point to the original source. This checks broad
compatibility, without refining types for signs, ranges, or integer-only positions.
A passing representative does not guarantee that every value of that type is valid.
Literal CSS values receive normal grammar validation.

Unknown or unresolved references, native `var()` values, incomplete syntax, and
unsupported XCSS transformations skip value checks while still allowing property
name checks. Custom properties accept unrestricted values. XCSS directives and
at-rule descriptors are excluded. At-rule validation, completion, and quick fixes
are not included. Newly introduced CSS may require a CSSTree data update.

## CSS value highlighting and colors

CSS functions, value keywords, and color literals have separate styles under
**Editor → Color Scheme → XCSS → CSS values**. Keywords follow CSS property
grammar, so font names and animation names retain their own meaning.

Literal named colors, hex, RGB/RGBA, and HSL/HSLA show WebStorm color swatches,
including in gradients, XCSS initializers, and parameter defaults. Click a swatch
to edit that literal with the native picker. Edits preserve hex/RGB/HSL families;
named colors become hex. References and computed colors do not get editable
swatches. Modern color spaces are not included yet.

Ctrl-hover underlines resolved symbols. Ctrl+click on a usage of a function,
injection, utility, constant, `@vars` variable, or global `:root` variable from a
`*.global.xcss` file navigates straight to its declaration. Ctrl+click on the
declaration itself opens the usages popup instead, across all XCSS modules;
`@vars` variables also list TypeScript usages such as `cssVars.gap`. Modules that
declare a custom property themselves shadow the global variable of the same name.

## Development

Install JDK 25 and Rust 1.99 (see rust-toolchain.toml), then run:

```sh
cargo test --workspace --locked -j 1
cargo clippy --workspace --all-targets --locked -- -D warnings
./gradlew test -Pcrossbreeze.nativeDebug=true
```

On Windows, launch a separate test WebStorm with the plugin built from the current
sources:

```powershell
.\scripts\run-test-ide.ps1
.\scripts\run-test-ide.ps1 -ProjectPath C:\Projects\MyApp
```

The script builds the Kotlin plugin and native executables, then loads them in
Gradle's isolated IDE sandbox. Debug native builds are the default; pass `-Release`
for optimized executables, or `-PrepareOnly` to build the sandbox without opening
the IDE. It prefers a cached WebStorm 2026.3 JetBrains runtime, then `JAVA_HOME`
or Java on `PATH`; use `-JavaHome` to select an installation explicitly. The first
run may download the IDE and build dependencies. Manual IDE testing is left to you.

Build a release executable and distribution files for a supported target:

```sh
cargo run --locked -p crossbreeze-build -- bundle --target windows-x86_64
```

Supported targets are linux-x86_64, linux-arm64, mac-x86_64, mac-arm64,
windows-x86_64, and windows-arm64. Cross-target builds require the corresponding
Rust target and linker. CI builds each bundle on its platform runner.

To assemble all six plugin ZIPs, supply every target bundle under dist/native,
then run:

```sh
./gradlew buildPluginVariants verifyPluginArchive -Pcrossbreeze.prebuiltNative=true
```

The native bundle manifest records the target, build profile, dependency notices,
and SHA-256 hashes. Archive verification rejects debug bundles, missing files,
and Node artifacts. CrossBreeze consumes XCSS 0.22.0 from crates.io, pinned in
Cargo.lock. The launchers, setup planner, and Gradle build use the Rust executable.

### Guided CrossFigma import

Open the **CrossBreeze** tool window and choose a target project/package directory.
Import a CrossFigma snapshot JSON, or choose direct import and run CrossFigma's
**Send design tokens to CrossBreeze** action. Direct import listens on loopback
port 38473 only while waiting; cancel it before using another receiver.

Importing does not generate files. Create or review `xcss.config.json` in the tool
window, choose the output directory, and map collection modes to themes and
screens. Each mapping row selects one collection; repeat the theme/screen name
for additional collections. Screens also require a media query. Unit mappings
support exact token names and prefixes. Save configuration, then choose
**Generate XCSS** to run the bundled XCSS CLI 0.22.0 without Node.js.

Snapshots are retained in local IDE workspace settings. Output directories with
a `.cross-figma.json` baseline use **Update XCSS** to refresh tokens and migrate
XCSS variable references. Keep this baseline with the generated files. Without
it, **Generate XCSS** writes tokens and creates the baseline, preserving existing
variable references. To migrate renames from older generated files, import the
previous snapshot with the bundled CLI first, then update with the new snapshot.
