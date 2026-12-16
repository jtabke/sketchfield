# Sketchfield generic release R8 rules (pure Android Views + Kotlin core; no vendor SDK or reflection serialization).
-keep class org.sketchfield.prototype.editor.** extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keepattributes SourceFile,LineNumberTable
