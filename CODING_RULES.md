# Labeling-vector - Coding Rules

## Core Principles

### 1. Simplicity First
- Always choose the simplest solution that works
- Avoid over-engineering and premature optimization
- If a simple approach works, don't complicate it

### 2. No Duplicate Code
- Extract common functionality into reusable methods/classes
- Use inheritance and composition appropriately
- DRY (Don't Repeat Yourself) is mandatory

### 3. Clean Code
- Clean up code when relevant
- Remove dead code, unused imports, commented-out code
- Refactor when code smells are detected

### 4. Focused Changes
- Only edit what is demanded
- Don't make unrelated changes in the same commit
- Keep pull requests focused and reviewable

### 5. Extensive Logging
- Write sufficient logging for easy debugging
- Use appropriate log levels (DEBUG, INFO, WARN, ERROR)
- Log entry/exit of important methods
- Log all errors with stack traces
- Include contextual information in log messages

### 6. Comprehensive Testing
- Write automated tests for all components
- Unit tests for business logic
- Integration tests for database operations
- Aim for high code coverage
- Tests must be fast and reliable

### 7. File Size Limits
- Keep files to maximum 400 lines of code
- Split large classes into smaller, focused ones
- Each class should have a single responsibility

### 8. Performance Focus
- Focus on memory caching and optimization
- Use lazy loading where appropriate
- Profile and optimize hot paths
- Consider memory usage for large datasets

### 9. No Mock Data in Production
- NEVER use mock data or mock implementations in production code
- Mocks are ONLY allowed in test files
- Always use real implementations with proper error handling

### 10. Real Implementations
- Use real implementations with proper error handling and fallbacks
- Handle edge cases gracefully
- Provide meaningful error messages to users

## Code Style

### Naming Conventions
- Classes: PascalCase (e.g., `ClipEmbeddingService`)
- Methods: camelCase (e.g., `extractMetadata()`)
- Constants: UPPER_SNAKE_CASE (e.g., `DEFAULT_THRESHOLD`)
- Variables: camelCase (e.g., `imageVector`)

### Documentation
- JavaDoc for all public classes and methods
- Inline comments for complex logic
- README files for modules and setup instructions

### Error Handling
- Use specific exception types
- Always log exceptions with context
- Provide user-friendly error messages
- Never swallow exceptions silently

### Database
- Use prepared statements (prevent SQL injection)
- Close resources properly (try-with-resources)
- Use transactions for multi-step operations
- Index frequently queried columns

## Project Structure

```
src/main/java/com/labelingvector/
├── App.java              # Application entry point
├── ui/                   # JavaFX UI components
│   ├── MainController.java
│   ├── ThresholdPanel.java
│   ├── ClusterView.java
│   └── ProgressPanel.java
├── service/              # Business logic
│   ├── ClipService.java
│   ├── ClusteringService.java
│   ├── LabelingService.java
│   ├── MetadataService.java
│   └── EmbeddingService.java
├── model/                # Data models
│   ├── Photo.java
│   ├── Cluster.java
│   ├── LabelHit.java
│   └── ImageMetadata.java
├── clip/                 # CLIP integration
│   ├── ClipModel.java
│   ├── TextEmbeddings.java
│   └── SimilarityScorer.java
└── util/                 # Utilities
    ├── LogManager.java
    ├── ImageUtils.java
    └── ExifUtils.java
```

## Git Workflow

- Commit frequently with meaningful messages
- Use feature branches for new functionality
- Write descriptive commit messages
- Tag releases with version numbers

## Dependencies

- Prefer well-maintained, popular libraries
- Document why each dependency is needed
- Keep dependencies up to date
- Minimize dependency count when possible
