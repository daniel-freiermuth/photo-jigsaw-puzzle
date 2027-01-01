# RFC: validate stored sources with `openSource` instead of a JVM copy of `android.net.Uri`

Status: proposal, needs a decision. Nothing in the app changes with this document.
Re-verified against 2c02d17.

## What exists

Whether a `SourceConfig` can become an `ImageSource` is decided in two places, two different ways:

- **On add**: `AppViewModel.acceptSource` (`app/src/main/java/dev/daniel/jigsaw/ui/AppViewModel.kt:306-316`)
  calls `openSource(config)`, by default `config.toImageSource(app.contentResolver)`
  (`AppViewModel.kt:149`). That is the real thing: `ImmichShareSource` runs `parseShareUrl` in its
  initializer (`ImmichShareSource.kt:27`), and `ResolverDocumentTree` calls
  `DocumentsContract.getTreeDocumentId(treeUri.toUri())` in its initializer (`LocalFolderSource.kt:107`).
  An `IllegalArgumentException` means `AddSourceResult.Invalid`, logged without its message.
- **On every config read**: `StoredSources.decode(entries)`
  (`app/src/main/java/dev/daniel/jigsaw/source/StoredSources.kt:40-58`) runs `requireBuildable` on each
  decoded entry and drops those that throw `IllegalArgumentException`. `requireBuildable` re-derives the
  answer without Android: `parseShareUrl` for Immich (the same function), and for folders a hand-written
  emulation of `Uri.parse(uri).pathSegments` as `android.net.Uri.StringUri` parses it (`uriPathSegments`:
  opaque URIs, authority ending at `/`, `\`, `?` or `#`, empty segments dropped) plus a copy of `Uri.decode`
  (`percentDecode`: ASCII-hex-only escapes, U+FFFD for malformed ones) and an `ESCAPE_LENGTH` constant.

## Why it was built

4859cb7 "fix: drop stored sources whose link or folder can't become a source": a corrupt or hand-edited
link or folder URI in the stored sources made `toImageSource` throw `IllegalArgumentException` inside the
gallery listing (`GalleryFeed`'s `list`, `AppViewModel.kt:207`), which `GalleryFeed` does not catch, so the
app crashed on every start. The check was put in the decoder, and because unit tests run on the plain JVM
(5a14cca dropped `isReturnDefaultValues`, so unstubbed Android calls fail), the folder rule was
re-implemented in Kotlin. 756377a moved it unchanged from `SourceStore` into `StoredSources`; 73b7051 (on
`fix/when-a-stored-immich-source-fails-parses-9258`, not on this branch) stops its log line from quoting the
share link.

## Payers today (searched across `app/src/main`, `app/src/test`, README, docs)

- `requireBuildable`, `uriPathSegments`, `percentDecode`, `ESCAPE_LENGTH` are private to `StoredSources`;
  `requireBuildable` has one call site, `StoredSources.kt:44`.
- `StoredSources.decode` is reached from `AppConfigSerializer.decode` (`AppConfig.kt:112`, every DataStore
  read of `config.json`) and from the SharedPreferences migration via `decode(String)` (`AppConfig.kt:50`).
- The decoded sources reach `toImageSource` on one production path only: `AppViewModel.init` assigns
  `sources = stored.sources` (`AppViewModel.kt:227`), and `GalleryFeed(sources = { sources }, list =
  { openSource(it).listImages() })` lists them (`AppViewModel.kt:202-207`). `sources` is otherwise only
  extended by `addSource` (already validated by `acceptSource`) and shrunk by `removeSource`.
- The other readers of the decoded config are the transforms passed to `persist` (`AppViewModel.kt:278`)
  by `addSource` (`it.sources + config`), `removeSource` (`filterNot`, `AppViewModel.kt:321`) and
  `updateSettings`, which only copy the list back to disk; none of them open a source.
- Every released writer validated on add (`addSource` calls `config.toImageSource(...)` before saving in
  v0.1.0 through v0.4.0), so only files the app did not write (corrupt or hand-edited) contain entries the
  check drops.
- Tests: `SourceParsingTest` "stored sources drop entries whose link or folder can't become a source"
  (`app/src/test/java/dev/daniel/jigsaw/source/SourceParsingTest.kt:116-142`, 12 cases incl. `%74ree`,
  fullwidth and Arabic-Indic digits, backslash in the authority) pins the emulation's fidelity to
  `android.net.Uri`, not a user-facing requirement.

## The simpler design

In `AppViewModel`, one private helper shared by add and load:

```kotlin
/** False if [config]'s link or folder isn't one of its kind; not logged, the message holds the link. */
private fun isBuildable(config: SourceConfig) = try {
    openSource(config).let { }
    true
} catch (_: IllegalArgumentException) {
    false
}
```

- `init`: `sources = stored.sources.filter(::isBuildable)`, and `keepOnlySources` gets the ids of that
  filtered list (as today it gets the ids of what `decode` returned).
- `acceptSource`: `if (!isBuildable(config)) return AddSourceResult.Invalid`, then the folder grant with its
  `SecurityException` catch as today.
- `StoredSources.decode(entries)` keeps its per-entry `SerializationException` handling and the duplicate-id
  filter, and loses `.also(::requireBuildable)` and the `IllegalArgumentException` catch.

The crash fix survives: the filter sits in front of the only path from a stored config to the listing.

## What would be deleted (production code only, estimate)

- `StoredSources.kt`: `ESCAPE_LENGTH` with its KDoc (3 lines), the `IllegalArgumentException` catch
  (4 lines), `requireBuildable` (12 lines + blank), `uriPathSegments` (17 + blank), `percentDecode` (20):
  about **−58 lines**, the file going from 111 to about 53.
- `AppViewModel.kt`: about **+8 lines** (the helper; `init` and `acceptSource` change in place).
- Net about **−50 production lines**. Concepts gone: two private functions and a constant, and with them a
  JVM copy of `android.net.Uri` parsing that has to track the platform's.
- Tests (not counted above): the 12-case `SourceParsingTest` goes; one `AppViewModelTest` case is added,
  where `openSource` throws `IllegalArgumentException` for a source stored in `config.json` and `vm.sources`
  (gallery and Settings) does not contain it while the other stored sources stay. The existing seam is there:
  `openSource` is a constructor parameter, and `AppViewModelTest.kt:629` already makes it throw for the add
  case.

## What changes, and who sees it

1. **An unbuildable entry stays in `config.json`.** Today `decode` drops it, so the next write
   (`persist`, any add/remove/settings change) removes it from the file. After the change the DataStore
   value still holds it; it is skipped on every start but never written out of the file, and since it never
   appears in Settings the user cannot remove it either. Its puzzle saves are still deleted by
   `keepOnlySources`. Seen by: nobody in the UI; anyone who reads the file. This is the reason for an RFC.
2. **The verdict comes from Android's own `Uri` / `DocumentsContract`**, not the emulation. Any URI on which
   the two disagree changes outcome, now always matching what listing would do. Seen by: owners of
   hand-edited files only.
3. **Duplicate ids interact differently.** Today an unbuildable entry is dropped before the duplicate-id
   filter, so a later valid entry with the same id survives. After the change the unbuildable one claims
   the id in `decode`, the later valid one is dropped as a repeat, and then the VM filters the first one too:
   neither shows. Seen by: hand-edited files with both a broken and a valid entry under one id.
4. **Where it runs**: in `init` on the main dispatcher instead of inside the DataStore read. Both
   constructors only parse strings (no I/O), so no visible cost.
5. **Log**: the drop is no longer logged by `StoredSources` (tag and wording change, or no line at all if
   `isBuildable` stays silent like `acceptSource`). Either way the share key stays out of the log, which the
   current HEAD line (`StoredSources.kt:50`, logging `e`) does not guarantee.

## The question to decide

Is it acceptable that a stored source which cannot become a source stays in `config.json`, skipped on
every start and not removable from Settings (difference 1, and with it 3), in exchange for deleting the
~55-line `android.net.Uri` emulation?

- **Yes**: apply the design above as is.
- **No, the file must still be cleaned**: the same design plus, in `init`, a
  `persist { it.copy(sources = it.sources.filter(::isBuildable)) }` when something was filtered. That keeps
  difference 1 away (a start with a broken entry then writes the file once) and costs a few more lines; it
  still deletes the emulation.
- **No, keep it in the decoder**: keep `StoredSources` as it is; the emulation stays and keeps needing to
  track `android.net.Uri`.
