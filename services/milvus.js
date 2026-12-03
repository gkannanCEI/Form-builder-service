const { MilvusClient, DataType } = require('@zilliz/milvus2-sdk-node');
const { GoogleGenerativeAI } = require("@google/generative-ai");
require('dotenv').config();

// Lazy client — created on first use so a missing Milvus server doesn't
// crash the process during module load.
let _milvusClient = null;

function getMilvusClient() {
  if (!_milvusClient) {
    _milvusClient = new MilvusClient({
      address: process.env.MILVUS_ADDRESS || 'localhost:19530',
      username: process.env.MILVUS_USERNAME,
      password: process.env.MILVUS_PASSWORD,
    });
  }
  return _milvusClient;
}

const COLLECTION_NAME = 'forms_knowledge_base';

// Initialize Google Generative AI for embeddings
const genAI = new GoogleGenerativeAI(process.env.GOOGLE_API_KEY);

// Function to generate embeddings using Google's embedding model
async function generateEmbedding(text) {
  try {
    const model = genAI.getGenerativeModel({ model: "gemini-embedding-2" });
    const result = await model.embedContent(text);
    return result.embedding.values;
  } catch (error) {
    console.error('Error generating embedding:', error);
    throw error;
  }
}

async function initMilvus() {
  // Throws on failure so the caller can decide whether it's fatal
  const client = getMilvusClient();
  const hasCollection = await client.hasCollection({
    collection_name: COLLECTION_NAME,
  });

  if (hasCollection.value) {
    console.log(`Collection ${COLLECTION_NAME} already exists, skipping creation.`);
    await client.loadCollectionSync({
      collection_name: COLLECTION_NAME,
    });
    console.log('Milvus collection loaded.');
    return;
  }

  console.log(`Creating Milvus collection: ${COLLECTION_NAME}`);
  await client.createCollection({
    collection_name: COLLECTION_NAME,
    fields: [
      {
        name: 'id',
        description: 'ID of the entry',
        data_type: DataType.Int64,
        is_primary_key: true,
        autoID: true,
      },
      {
        name: 'kb_id',
        description: 'PostgreSQL ID',
        data_type: DataType.VarChar,
        max_length: 36,
      },
      {
        name: 'vector',
        description: 'Vector embedding',
        data_type: DataType.FloatVector,
        dim: 3072,
      },
      {
        name: 'content',
        description: 'Text content',
        data_type: DataType.VarChar,
        max_length: 65535,
      },
      {
        name: 'metadata',
        description: 'JSON metadata',
        data_type: DataType.JSON,
      },
    ],
  });

  await client.createIndex({
    collection_name: COLLECTION_NAME,
    field_name: 'vector',
    index_name: 'vector_index',
    index_type: 'IVF_FLAT',
    metric_type: 'L2',
    params: { nlist: 1024 },
  });

  await client.loadCollectionSync({
    collection_name: COLLECTION_NAME,
  });

  console.log('Milvus collection created and loaded.');
}

async function upsertToMilvus(kbId, content, metadata) {
  try {
    console.log(`Starting Milvus indexing for ${kbId}...`);
    const client = getMilvusClient();
    
    // Ensure collection is loaded
    try {
      await client.loadCollectionSync({
        collection_name: COLLECTION_NAME,
      });
    } catch (loadError) {
      console.log('Collection already loaded or load error:', loadError.message);
    }
    
    // Generate embedding using Google Generative AI
    console.log('Generating embedding vector...');
    const vector = await generateEmbedding(content);
    console.log(`Generated vector with ${vector.length} dimensions`);
    
    // Delete if exists
    console.log('Checking for existing entry...');
    try {
      await client.delete({
        collection_name: COLLECTION_NAME,
        filter: `kb_id == "${kbId}"`,
      });
      console.log('Deleted existing entry (if any)');
    } catch (deleteError) {
      console.log('No existing entry to delete or delete error:', deleteError.message);
    }

    // Insert new entry
    console.log('Inserting new entry...');
    const insertResult = await client.insert({
      collection_name: COLLECTION_NAME,
      data: [
        {
          kb_id: kbId,
          vector: vector,
          content: content.substring(0, 65535),
          metadata: metadata,
        },
      ],
    });
    console.log('Insert result:', insertResult);
    
    // Flush to ensure data is persisted
    console.log('Flushing collection...');
    await client.flush({
      collection_names: [COLLECTION_NAME],
    });
    console.log(`✓ Successfully indexed item ${kbId} in Milvus`);
    
    return insertResult;
  } catch (error) {
    console.error('✗ Error indexing in Milvus:', error);
    throw error;
  }
}

async function removeFromMilvus(kbId) {
  try {
    await getMilvusClient().delete({
      collection_name: COLLECTION_NAME,
      filter: `kb_id == "${kbId}"`,
    });
    console.log(`Removed item ${kbId} from Milvus`);
  } catch (error) {
    console.error('Error removing from Milvus:', error);
  }
}

async function searchMilvus(query, userId, limit = 5) {
  try {
    const vector = await generateEmbedding(query);
    
    const results = await getMilvusClient().search({
      collection_name: COLLECTION_NAME,
      vector: vector,
      filter: `metadata["userId"] == "${userId}"`,
      output_fields: ['content', 'metadata', 'kb_id'],
      limit: limit,
    });
    return results.results;
  } catch (error) {
    console.error('Error searching Milvus:', error);
    return [];
  }
}

module.exports = {
  get milvusClient() { return getMilvusClient(); },
  initMilvus,
  upsertToMilvus,
  removeFromMilvus,
  searchMilvus,
};