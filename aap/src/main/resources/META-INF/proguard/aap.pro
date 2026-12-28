# protobuf-javalite looks up message fields by name through reflection, and its JAR ships no rules.
-keepclassmembers class aap_protobuf.** extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}
