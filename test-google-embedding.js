const { GoogleGenerativeAI } = require("@google/generative-ai");
require('dotenv').config();

const genAI = new GoogleGenerativeAI(process.env.GOOGLE_API_KEY);

async function testEmbedding() {
  console.log('╔════════════════════════════════════════════════════════════╗');
  console.log('║    Testing Google Generative AI Embedding (Direct SDK)    ║');
  console.log('╚════════════════════════════════════════════════════════════╝\n');

  const testText = "This is a test document for embedding generation.";
  
  try {
    console.log('1. Initializing embedding model...');
    const model = genAI.getGenerativeModel({ model: "embedding-001" });
    console.log('   ✓ Model initialized\n');

    console.log('2. Generating embedding...');
    console.log(`   Text: "${testText}"`);
    const result = await model.embedContent(testText);
    console.log('   ✓ Embedding generated\n');

    console.log('3. Embedding details:');
    console.log(`   Dimensions: ${result.embedding.values.length}`);
    console.log(`   Sample values: [${result.embedding.values.slice(0, 5).map(v => v.toFixed(4)).join(', ')}...]`);
    console.log(`   Type: ${typeof result.embedding.values[0]}\n`);

    console.log('╔════════════════════════════════════════════════════════════╗');
    console.log('║              ✓✓✓ EMBEDDING TEST SUCCESSFUL ✓✓✓            ║');
    console.log('║                                                            ║');
    console.log('║   Google Generative AI embeddings are working!            ║');
    console.log('║   Model: embedding-001                                     ║');
    console.log(`║   Vector dimensions: ${result.embedding.values.length}                                    ║`);
    console.log('╚════════════════════════════════════════════════════════════╝');

  } catch (error) {
    console.error('\n✗ ERROR:', error.message);
    console.error('Full error:', error);
    
    console.log('\n╔════════════════════════════════════════════════════════════╗');
    console.log('║                  ✗ EMBEDDING TEST FAILED                  ║');
    console.log('╚════════════════════════════════════════════════════════════╝');
  }
}

testEmbedding().then(() => {
  process.exit(0);
}).catch(err => {
  console.error('Fatal error:', err);
  process.exit(1);
});
