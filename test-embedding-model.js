const { GoogleGenerativeAIEmbeddings } = require("@langchain/google-genai");
require('dotenv').config();

async function testEmbeddingModels() {
  console.log('╔════════════════════════════════════════════════════════════╗');
  console.log('║         Testing Google Gemini Embedding Models            ║');
  console.log('╚════════════════════════════════════════════════════════════╝\n');

  const testText = "This is a test document for embedding generation.";
  const modelsToTest = [
    "text-embedding-004",
    "embedding-001",
    "models/embedding-001",
    "models/text-embedding-004",
    "embedding-gecko-001",
    "models/embedding-gecko-001",
    "text-embedding-gecko-001",
    "models/text-embedding-gecko-001",
  ];

  for (const modelName of modelsToTest) {
    console.log(`\nTesting model: ${modelName}`);
    console.log('─'.repeat(60));
    
    try {
      const embeddings = new GoogleGenerativeAIEmbeddings({
        apiKey: process.env.GOOGLE_API_KEY,
        modelName: modelName,
      });

      console.log('   Generating embedding...');
      const vector = await embeddings.embedQuery(testText);
      
      console.log(`   ✓ SUCCESS!`);
      console.log(`   Vector dimensions: ${vector.length}`);
      console.log(`   Sample values: [${vector.slice(0, 5).map(v => v.toFixed(4)).join(', ')}...]`);
      console.log(`\n   ✓✓✓ WORKING MODEL FOUND: ${modelName} ✓✓✓\n`);
      
      // If we found a working model, stop testing
      break;
      
    } catch (error) {
      console.log(`   ✗ FAILED: ${error.message.substring(0, 100)}...`);
    }
  }

  console.log('\n╔════════════════════════════════════════════════════════════╗');
  console.log('║                    Test Complete                          ║');
  console.log('╚════════════════════════════════════════════════════════════╝');
}

testEmbeddingModels().then(() => {
  process.exit(0);
}).catch(err => {
  console.error('Fatal error:', err);
  process.exit(1);
});
