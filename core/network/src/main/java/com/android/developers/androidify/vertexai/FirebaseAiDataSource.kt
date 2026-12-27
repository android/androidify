/*
 * Copyright 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.developers.androidify.vertexai

import android.graphics.Bitmap
import com.android.developers.androidify.RemoteConfigDataSource
import com.android.developers.androidify.model.GeneratedPrompt
import com.android.developers.androidify.model.ImageValidationError
import com.android.developers.androidify.model.ValidatedDescription
import com.android.developers.androidify.model.ValidatedImage
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.HarmBlockThreshold
import com.google.firebase.ai.type.HarmCategory
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.SafetySetting
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.asImageOrNull
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

interface FirebaseAiDataSource {
    suspend fun validatePromptHasEnoughInformation(inputPrompt: String): ValidatedDescription
    suspend fun validateImageHasEnoughInformation(image: Bitmap): ValidatedImage
    suspend fun generateDescriptivePromptFromImage(image: Bitmap): ValidatedDescription
    suspend fun generateImageFromPromptAndSkinTone(prompt: String, skinTone: String): Bitmap
    suspend fun generatePrompt(prompt: String): GeneratedPrompt
    suspend fun generateImageWithEdit(image: Bitmap, backgroundPrompt: String): Bitmap
}

@OptIn(PublicPreviewAPI::class)
@Singleton
class FirebaseAiDataSourceImpl @Inject constructor(
    private val remoteConfigDataSource: RemoteConfigDataSource,
) : FirebaseAiDataSource {
    private fun createGenerativeTextModel(
        jsonSchema: Schema,
        temperature: Float? = null,
    ): GenerativeModel {
        return Firebase.ai(backend = GenerativeBackend.vertexAI()).generativeModel(
            modelName = remoteConfigDataSource.textModelName(),
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = jsonSchema
                this.temperature = temperature
            },
            safetySettings = listOf(
                SafetySetting(HarmCategory.HARASSMENT, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.HATE_SPEECH, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.SEXUALLY_EXPLICIT, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.DANGEROUS_CONTENT, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.CIVIC_INTEGRITY, HarmBlockThreshold.LOW_AND_ABOVE),
            ),
        )
    }

    private fun createGenerativeImageModel(): GenerativeModel {
        return Firebase.ai(backend = GenerativeBackend.vertexAI()).generativeModel(
            modelName = remoteConfigDataSource.imageModelName(),
            generationConfig = generationConfig {
                responseModalities = listOf(
                    ResponseModality.IMAGE,
                )
            },
            safetySettings = listOf(
                SafetySetting(HarmCategory.HARASSMENT, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.HATE_SPEECH, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.SEXUALLY_EXPLICIT, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.DANGEROUS_CONTENT, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.CIVIC_INTEGRITY, HarmBlockThreshold.LOW_AND_ABOVE),
            ),
        )
    }

    override suspend fun validatePromptHasEnoughInformation(inputPrompt: String): ValidatedDescription {
        val jsonSchema = Schema.obj(
            mapOf("success" to Schema.boolean(), "user_description" to Schema.string()),
            optionalProperties = listOf("user_description"),
        )
        val generativeModel = createGenerativeTextModel(jsonSchema)

        return executeTextValidation(
            generativeModel,
            "${remoteConfigDataSource.promptTextVerify()}. The input prompt is as follows:`$inputPrompt`.",
        )
    }

    override suspend fun validateImageHasEnoughInformation(image: Bitmap): ValidatedImage {
        val jsonSchema = Schema.obj(
            properties = mapOf(
                "success" to Schema.boolean(),
                "error" to Schema.enumeration(
                    values = ImageValidationError.entries.map { it.description },
                    description = "Error message",
                    nullable = true,
                ),
            ),
            optionalProperties = listOf("error"),
        )
        val generativeModel = createGenerativeTextModel(jsonSchema)

        return executeImageValidation(
            generativeModel,
            remoteConfigDataSource.promptImageValidation(),
            image,
        )
    }

    override suspend fun generateDescriptivePromptFromImage(image: Bitmap): ValidatedDescription {
        val jsonSchema = Schema.obj(
            properties = mapOf(
                "success" to Schema.boolean(),
                "user_description" to Schema.string(),
            ),
            optionalProperties = listOf("user_description"),
        )
        val generativeModel = createGenerativeTextModel(jsonSchema)

        return executeImageDescriptionGeneration(
            generativeModel,
            remoteConfigDataSource.promptImageDescription(),
            image,
        )
    }

    private fun createFineTunedModel(): GenerativeModel {
        return Firebase.ai.generativeModel(
            remoteConfigDataSource.getFineTunedModelName(),
            safetySettings = listOf(
                SafetySetting(HarmCategory.HARASSMENT, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.HATE_SPEECH, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.SEXUALLY_EXPLICIT, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.DANGEROUS_CONTENT, HarmBlockThreshold.LOW_AND_ABOVE),
                SafetySetting(HarmCategory.CIVIC_INTEGRITY, HarmBlockThreshold.LOW_AND_ABOVE),
            ),
        )
    }

    override suspend fun generateImageFromPromptAndSkinTone(
        prompt: String,
        skinTone: String,
    ): Bitmap {
        val basePromptTemplate = remoteConfigDataSource.promptImageGenerationWithSkinTone()
        val imageGenerationPrompt = basePromptTemplate
            .replace("{prompt}", prompt)
            .replace("{skinTone}", skinTone)
        if (remoteConfigDataSource.useImagen()) {
            val generativeModel = createGenerativeImageModel()
            return executeImageGeneration(
                generativeModel,
                imageGenerationPrompt,
            )
        } else {
            val fineTunedModel = createFineTunedModel()
            val response = fineTunedModel.generateContent(imageGenerationPrompt)
            return response.candidates.firstOrNull()?.content?.parts?.firstOrNull()?.asImageOrNull()
                ?: throw IllegalStateException("Could not extract image from fine-tuned model response")
        }
    }

    private suspend fun executeTextValidation(
        generativeModel: GenerativeModel,
        prompt: String,
    ): ValidatedDescription {
        val response = generativeModel.generateContent(prompt)
        val jsonResponse = Json.parseToJsonElement(response.text!!)
        val isSuccess = jsonResponse.jsonObject["success"]?.jsonPrimitive?.booleanOrNull == true
        val userDescription = jsonResponse.jsonObject["user_description"]?.jsonPrimitive?.contentOrNull
        return ValidatedDescription(isSuccess, userDescription)
    }

    private suspend fun executeImageValidation(
        generativeModel: GenerativeModel,
        prompt: String,
        image: Bitmap,
    ): ValidatedImage {
        val response = generativeModel.generateContent(
            content {
                text(prompt)
                image(image)
            },
        )
        val jsonResponse = Json.parseToJsonElement(response.text!!)
        val isSuccess = jsonResponse.jsonObject["success"]?.jsonPrimitive?.booleanOrNull == true
        val error = jsonResponse.jsonObject["error"]?.jsonPrimitive?.content
        val errorEnum = ImageValidationError.entries.find { it.description == error }
        return ValidatedImage(isSuccess, errorEnum)
    }

    private suspend fun executeImageDescriptionGeneration(
        generativeModel: GenerativeModel,
        prompt: String,
        image: Bitmap,
    ): ValidatedDescription {
        val response = generativeModel.generateContent(
            content {
                text(prompt)
                image(image)
            },
        )
        val jsonResponse = Json.parseToJsonElement(response.text!!)
        val isSuccess = jsonResponse.jsonObject["success"]?.jsonPrimitive?.booleanOrNull == true
        val userDescription = jsonResponse.jsonObject["user_description"]?.jsonPrimitive?.contentOrNull
        return ValidatedDescription(isSuccess, userDescription)
    }

    private suspend fun executeImageGeneration(
        generativeModel: GenerativeModel,
        prompt: String,
    ): Bitmap {
        val response = generativeModel.generateContent(prompt)
        val image = response.candidates.firstOrNull()
            ?.content?.parts?.firstNotNullOfOrNull { it.asImageOrNull() }
        return image ?: throw IllegalStateException("Could not extract image from model response")
    }

    override suspend fun generatePrompt(prompt: String): GeneratedPrompt {
        val jsonSchema = Schema.obj(
            properties = mapOf(
                "success" to Schema.boolean(),
                "generated_prompt" to Schema.array(Schema.string()),
            ),
            optionalProperties = listOf("generated_prompt"),
        )
        val generativeModel = createGenerativeTextModel(jsonSchema, temperature = 0.75f)
        return executePromptGeneration(generativeModel, prompt)
    }

    override suspend fun generateImageWithEdit(
        image: Bitmap,
        backgroundPrompt: String,
    ): Bitmap {
        val model = Firebase.ai(backend = GenerativeBackend.googleAI()).generativeModel(
            modelName = remoteConfigDataSource.getImageGenerationEditsModelName(),
            generationConfig = generationConfig {
                responseModalities = listOf(
                    ResponseModality.TEXT,
                    ResponseModality.IMAGE,
                )
            },
        )
        val prompt = content {
            text(backgroundPrompt)
            image(image)
        }
        val response = model.generateContent(prompt)
        val image = response.candidates.firstOrNull()
            ?.content?.parts?.firstNotNullOfOrNull { it.asImageOrNull() }
        return image ?: throw IllegalStateException("Could not extract image from model response")
    }

    private suspend fun executePromptGeneration(
        generativeModel: GenerativeModel,
        prompt: String,
    ): GeneratedPrompt {
        val response = generativeModel.generateContent(
            content {
                text(prompt)
            },
        )
        val jsonResponse = Json.parseToJsonElement(response.text!!)
        val isSuccess = jsonResponse.jsonObject["success"]?.jsonPrimitive?.booleanOrNull == true
        val content = jsonResponse.jsonObject["generated_prompt"]
        val generatedPrompts = if (content != null) {
            Json.decodeFromJsonElement<List<String>>(content)
        } else {
            null
        }
        return GeneratedPrompt(isSuccess, generatedPrompts)
    }
}
