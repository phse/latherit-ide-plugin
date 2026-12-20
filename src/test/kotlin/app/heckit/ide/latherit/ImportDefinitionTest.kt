package app.heckit.ide.latherit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportDefinitionTest {
    @Test
    fun recognizesWsdlAndOpenApi() {
        assertTrue(LatherItImports.looksLikeDefinition("service.wsdl", ""))
        assertTrue(LatherItImports.looksLikeDefinition("service.xml", """<definitions xmlns="http://schemas.xmlsoap.org/wsdl/">"""))
        assertTrue(LatherItImports.looksLikeDefinition("api.json", """{"openapi": "3.0.1", "info": {}}"""))
        assertTrue(LatherItImports.looksLikeDefinition("api.yaml", "# Demo\nopenapi: 3.1.0\ninfo:\n"))
        assertTrue(LatherItImports.looksLikeDefinition("old.yml", "swagger: '2.0'\n"))
    }

    @Test
    fun ignoresOtherFiles() {
        assertFalse(LatherItImports.looksLikeDefinition("pom.xml", "<project/>"))
        assertFalse(LatherItImports.looksLikeDefinition("package.json", """{"name": "x", "description": "openapi tools"}"""))
        assertFalse(LatherItImports.looksLikeDefinition("ci.yaml", "steps:\n  - run: swagger-cli validate\n"))
        assertFalse(LatherItImports.candidateName("demo.latherit.yaml"))
        assertFalse(LatherItImports.candidateName("readme.md"))
    }
}
