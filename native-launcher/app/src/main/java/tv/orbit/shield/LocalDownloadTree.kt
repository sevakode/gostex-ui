package tv.orbit.shield

// Exact identity of the app-owned tree. Never infer a grant from a URI prefix.
internal const val LOCAL_DOWNLOAD_AUTHORITY = "tv.orbit.shield.local-downloads"
internal const val LOCAL_DOWNLOAD_ROOT = "local"
internal const val LOCAL_DOWNLOAD_TREE = "content://$LOCAL_DOWNLOAD_AUTHORITY/tree/$LOCAL_DOWNLOAD_ROOT"
