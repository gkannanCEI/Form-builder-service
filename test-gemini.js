require('dotenv').config();
const { ChatGoogleGenerativeAI } = require('@langchain/google-genai');

async function testGemini() {
  try {
    console.log('Testing Gemini API...');
    console.log('API Key:', process.env.GOOGLE_API_KEY ? `Set (${process.env.GOOGLE_API_KEY.substring(0, 10)}...)` : 'Not set');
    
    // Try different model names
    const modelNames = ['gemini-2.5-pro', 'gemini-1.5-flash-latest', 'gemini-1.5-pro-latest', 'gemini-pro'];
    
    for (const modelName of modelNames) {
      try {
        console.log(`\nTrying model: ${modelName}`);
        const model = new ChatGoogleGenerativeAI({
          apiKey: process.env.GOOGLE_API_KEY,
          modelName: modelName,
          temperature: 0.7,
        });

        const response = await model.invoke('Say hello in one sentence.');
        console.log('✓ Success! Response:', response.content);
        console.log(`\nWorking model: ${modelName}`);
        break;
      } catch (err) {
        console.log(`✗ Failed with ${modelName}:`, err.message.split('\n')[0]);
      }
    }
  } catch (error) {
    console.error('Error:', error.message);
  }
}

testGemini();
