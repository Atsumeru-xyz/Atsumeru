package xyz.atsumeru.web.controller.rest.uploader;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.SneakyThrows;
import org.apache.commons.io.FilenameUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import xyz.atsumeru.web.archive.CBZPacker;
import xyz.atsumeru.web.archive.iterator.SevenZipIterator;
import xyz.atsumeru.web.component.Localization;
import xyz.atsumeru.web.configuration.FileWatcherConfiguration;
import xyz.atsumeru.web.exception.UploadArchiveException;
import xyz.atsumeru.web.helper.RestHelper;
import xyz.atsumeru.web.manager.Workspace;
import xyz.atsumeru.web.manager.cache.AtsumeruCache;
import xyz.atsumeru.web.model.AtsumeruMessage;
import xyz.atsumeru.web.repository.BooksRepository;
import xyz.atsumeru.web.util.ContentDetector;
import xyz.atsumeru.web.util.EnumUtils;
import xyz.atsumeru.web.util.FileUtils;
import xyz.atsumeru.web.util.StringUtils;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.zip.Deflater;

@RestController
@RequestMapping(UploaderApiController.ROOT_ENDPOINT)
@PreAuthorize("hasRole('ADMIN') or hasAuthority('UPLOADER')")
@Tag(name = "Upload", description = "API for uploading new archives into server")
public class UploaderApiController {
    private static final Logger logger = LoggerFactory.getLogger(UploaderApiController.class.getSimpleName());

    public static final String ROOT_ENDPOINT = "/api/v1/uploader";
    private static final String UPLOAD_ENDPOINT = "/upload";

    @Operation(summary = "Upload file", description = "Upload archive file into server with optional parameters (override existing, repack, archive type)")
    @PostMapping(UPLOAD_ENDPOINT)
    public ResponseEntity<AtsumeruMessage> uploadFile(@RequestParam("hash") String hash,
                                                      @RequestParam(value = "override", defaultValue = "false", required = false) boolean overrideFile,
                                                      @RequestParam(value = "repack", defaultValue = "false", required = false) boolean repackArchive,
                                                      @RequestParam(value = "type", defaultValue = "CBZ", required = false) String archiveType,
                                                      @RequestParam("file") MultipartFile file) {
        if (!BooksRepository.isSeriesHash(hash)) {
            return RestHelper.createResponseMessage(
                    Localization.toLocale("error.upload.serie_not_exist"),
                    HttpStatus.NOT_FOUND.value(),
                    HttpStatus.OK
            );
        }
        if (!file.isEmpty()) {
            if (StringUtils.isEmpty(file.getOriginalFilename())) {
                return RestHelper.createResponseMessage(
                        Localization.toLocale("error.upload.empty_filename"),
                        HttpStatus.NOT_ACCEPTABLE.value(),
                        HttpStatus.OK
                );
            }

            FileWatcherConfiguration.destroy();

            try {
                File serieFolder = new File(BooksRepository.getBookDetails(hash).getFolder()).getCanonicalFile();
                String targetFileName = FilenameUtils.getName(file.getOriginalFilename());

                if (StringUtils.isEmpty(targetFileName)) {
                    return RestHelper.createResponseMessage(
                            Localization.toLocale("error.upload.empty_filename"),
                            HttpStatus.NOT_ACCEPTABLE.value(),
                            HttpStatus.OK
                    );
                }

                File targetFile = new File(serieFolder, targetFileName).getCanonicalFile();
                if (!targetFile.getPath().startsWith(serieFolder.getPath() + File.separator)) {
                    return RestHelper.createResponseMessage(
                            Localization.toLocale("error.upload.error"),
                            HttpStatus.BAD_REQUEST.value(),
                            HttpStatus.OK
                    );
                }

                ResponseEntity<AtsumeruMessage> message = writeMultipartFile(file, targetFile, overrideFile);

                if (repackArchive && ContentDetector.isRepackableArchive(targetFile.toPath())) {
                    return repackArchive(targetFile, EnumUtils.valueOf(CBZPacker.ArchiveType.class, archiveType));
                }

                AtsumeruCache.evictAll();
                return message;
            } catch (IOException | IllegalArgumentException e) {
                throw new UploadArchiveException();
            } finally {
                FileWatcherConfiguration.start();
            }
        } else {
            return RestHelper.createResponseMessage(
                    Localization.toLocale("error.upload.empty_file"),
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE.value(),
                    HttpStatus.OK
            );
        }
    }

    private ResponseEntity<AtsumeruMessage> writeMultipartFile(MultipartFile file, File resultFile, boolean overrideFile) {
        if (!resultFile.exists() || overrideFile) {
            BufferedOutputStream bos = null;
            try {
                byte[] bytes = file.getBytes();
                bos = new BufferedOutputStream(new FileOutputStream(resultFile));
                bos.write(bytes);
                bos.close();

                return RestHelper.createResponseMessage(
                        Localization.toLocale("success.upload.file_uploaded"),
                        HttpStatus.OK
                );
            } catch (Exception e) {
                return RestHelper.createResponseMessage(
                        Localization.toLocale("error.upload.unable_to_load_with_exception", file.getOriginalFilename(), e.getMessage()),
                        HttpStatus.INTERNAL_SERVER_ERROR.value(),
                        HttpStatus.OK
                );
            } finally {
                FileUtils.closeLoudly(bos);
            }
        } else {
            return RestHelper.createResponseMessage(
                    Localization.toLocale("error.upload.file_exists", file.getOriginalFilename()),
                    HttpStatus.FORBIDDEN.value(),
                    HttpStatus.OK
            );
        }
    }

    @SneakyThrows
    private ResponseEntity<AtsumeruMessage> repackArchive(File inputFile, CBZPacker.ArchiveType archiveType) {
        String absoluteFilePath = inputFile.getAbsolutePath();
        String outputArchivePath = inputFile.getParent();
        String fileName = FileUtils.getFileName(absoluteFilePath);
        String fileExt = FileUtils.getFileExt(absoluteFilePath);
        String outputTempDir = new File(Workspace.TEMP_DIR, FileUtils.addPathSlash(fileName)).getAbsolutePath();

        if (StringUtils.equalsIgnoreCase(fileExt, archiveType.toString())) {
            return RestHelper.createResponseMessage(
                    Localization.toLocale("success.upload.file_uploaded_not_repacked"),
                    HttpStatus.OK
            );
        }

        CBZPacker packer = new CBZPacker(outputTempDir);

        logger.info("Unpacking file at " + absoluteFilePath);
        boolean success = SevenZipIterator.unpack(inputFile, outputTempDir);
        if (success) {
            logger.info("Repacking file from temp dir... ");
            packer.setOutputDir(outputArchivePath)
                    .setPackVariant(CBZPacker.PackVariant.CONTENT_OF_CURRENT_FOLDER)
                    .setOutputFileNameVariant(CBZPacker.CBZNameVariant.CURRENT_FOLDER_NAME)
                    .setCompressionLevel(Deflater.NO_COMPRESSION)
                    .setArchiveType(archiveType);


            packer.pack();
            inputFile.delete();
            FileUtils.deleteDirectory(new File(outputTempDir));
            logger.info("Deleted file after repack: " + absoluteFilePath);

            return RestHelper.createResponseMessage(
                    Localization.toLocale("success.upload.file_uploaded_and_repacked"),
                    HttpStatus.OK
            );
        } else {
            logger.error("Unable to unpack file");
            return RestHelper.createResponseMessage(
                    Localization.toLocale("error.upload.unable_to_unpack_file"),
                    HttpStatus.UNPROCESSABLE_ENTITY.value(),
                    HttpStatus.OK
            );
        }
    }
}
