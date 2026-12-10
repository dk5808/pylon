# Compose auto click tracking reads the semantics owner through reflection.
-keepclassmembers class androidx.compose.ui.platform.AndroidComposeView {
    public androidx.compose.ui.semantics.SemanticsOwner getSemanticsOwner();
}
