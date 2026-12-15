import torch
from transformers import AutoTokenizer, AutoModel, AutoModelForSequenceClassification
from fastapi import FastAPI
from pydantic import BaseModel
app=FastAPI()
EMBED='BAAI/bge-small-zh-v1.5'
RERANK='BAAI/bge-reranker-base'
emb_tok=AutoTokenizer.from_pretrained(EMBED)
emb=AutoModel.from_pretrained(EMBED,use_safetensors=True).eval()
rank_tok=AutoTokenizer.from_pretrained(RERANK)
rank=AutoModelForSequenceClassification.from_pretrained(RERANK,use_safetensors=True).eval()
class Embedding(BaseModel):
 model:str
 input:list[str]
class Rerank(BaseModel):
 model:str
 query:str
 documents:list[str]
@app.get('/health')
def health(): return {'embedding':EMBED,'rerank':RERANK}
@app.post('/v1/embeddings')
def embedding(body:Embedding):
 with torch.inference_mode():
  tokens=emb_tok(body.input,padding=True,truncation=True,max_length=512,return_tensors='pt')
  vec=torch.nn.functional.normalize(emb(**tokens).last_hidden_state[:,0],p=2,dim=1)
 return {'data':[{'index':i,'embedding':v.tolist()} for i,v in enumerate(vec)]}
@app.post('/v1/reranks')
def rerank(body:Rerank):
 with torch.inference_mode():
  tokens=rank_tok([[body.query,d] for d in body.documents],padding=True,truncation=True,max_length=512,return_tensors='pt')
  scores=torch.sigmoid(rank(**tokens).logits.view(-1)).tolist()
 return {'results':[{'index':i,'relevance_score':s} for i,s in enumerate(scores)]}
