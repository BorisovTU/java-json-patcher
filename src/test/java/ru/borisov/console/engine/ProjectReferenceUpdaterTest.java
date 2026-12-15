package ru.borisov.console.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.borisov.console.model.PatchModels.ChangeOperation;
import ru.borisov.console.model.PatchModels.TargetSpec;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ProjectReferenceUpdaterTest {

    @TempDir
    Path tempRoot;

    @Test
    void shouldUpdateStringLiteralsContainingFqn() throws Exception {
        Path consumerFile = tempRoot.resolve("src/main/java/com/app/Consumer.java");
        java.nio.file.Files.createDirectories(consumerFile.getParent());
        java.nio.file.Files.writeString(consumerFile, """
            package com.app;
            public class Consumer {
            public void doSomething() {
            String className = "com.old.OldClass";
            try {
            Class.forName("com.old.OldClass");
            } catch (Exception e) {}
            }
            }
            """);
        Path oldClassFile = tempRoot.resolve("src/main/java/com/old/OldClass.java");
        java.nio.file.Files.createDirectories(oldClassFile.getParent());
        java.nio.file.Files.writeString(oldClassFile, """
            package com.old;
            public class OldClass {}
            """);
        ProjectWorkspace ws = new ProjectWorkspace(false, false);
        ChangeOperation op = new ChangeOperation();
        op.action = ru.borisov.console.model.PatchModels.ActionType.MODIFY;
        op.targetType = ru.borisov.console.model.PatchModels.TargetType.JAVA_TYPE;
        op.filePath = "src/main/java/com/old/OldClass.java";
        op.target = new TargetSpec();
        op.target.enclosingType = "OldClass";
        op.payload = java.util.Map.of("newName", "NewClass", "moveToPackage", "com.new");
        ProjectReferenceUpdater updater = new ProjectReferenceUpdater(new AstHelper(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_21, new com.fasterxml.jackson.databind.ObjectMapper()));
        updater.updateReferences(tempRoot, ws, "com.old.OldClass", "com.new.NewClass");
        ws.commit();
        String updatedContent = java.nio.file.Files.readString(consumerFile);
        assertTrue(updatedContent.contains("\"com.new.NewClass\""), "String literal should be updated to new FQN");
        assertTrue(updatedContent.contains("Class.forName(\"com.new.NewClass\")"), "Class.forName string should be updated");
        assertFalse(updatedContent.contains("\"com.old.OldClass\""), "Old FQN string literal should be removed");
    }
}
