package dev.codeoss.android;

import java.io.IOException;
import java.io.InputStream;

/** Where the bundled web files come from (Android assets in the app, a map in tests). */
interface AssetSource {

    /**
     * Opens a bundled file by relative path, for example {@code web/out/nls.messages.js}.
     *
     * @throws java.io.FileNotFoundException if there is no such file
     */
    InputStream open(String path) throws IOException;
}
