# ViewModelProvider instantiates ViewModel subclasses reflectively.
-keep class * extends androidx.lifecycle.ViewModel { <init>(); }

# Keep signatures and metadata used by Kotlin/AndroidX reflection.
-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod
